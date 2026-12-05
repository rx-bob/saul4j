package dev.saul4j.internal.verify;

import dev.saul4j.SaulRejectionCode;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.JumpInsnNode;
import org.objectweb.asm.tree.LabelNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.LineNumberNode;
import org.objectweb.asm.tree.LookupSwitchInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.TableSwitchInsnNode;
import org.objectweb.asm.tree.TypeInsnNode;

import static org.objectweb.asm.Opcodes.*;

/** Checks the compiled subset shared by the refinement engines. */
final class PrimitiveBytecode {
    private static final String OBJECT = "java/lang/Object";
    private static final String STRING = "Ljava/lang/String;";
    private static final String CODE_INTERFACE = Type.getInternalName(SaulRejectionCode.class);
    private static final Set<String> TRUSTED_EXCEPTIONS = Set.of("java/lang/RuntimeException",
            "java/lang/IllegalArgumentException", "java/lang/IllegalStateException");
    private static final Set<Integer> SIMPLE = Set.of(
            NOP, ICONST_M1, ICONST_0, ICONST_1, ICONST_2, ICONST_3, ICONST_4, ICONST_5, LCONST_0, LCONST_1,
            BIPUSH, SIPUSH, ILOAD, LLOAD, ALOAD, ISTORE, LSTORE, ASTORE, IINC,
            POP, POP2, DUP, DUP_X1, DUP_X2, DUP2, DUP2_X1, DUP2_X2, SWAP,
            IADD, LADD, ISUB, LSUB, IMUL, LMUL, IDIV, LDIV, IREM, LREM, INEG, LNEG,
            ISHL, LSHL, ISHR, LSHR, IUSHR, LUSHR, IAND, LAND, IOR, LOR, IXOR, LXOR,
            I2L, L2I, I2B, I2C, I2S, LCMP, IRETURN, LRETURN, RETURN, ATHROW);

    private final Class<?> subject;
    private final Map<String, Class<?>> subjectClasses = new HashMap<>();
    private final Map<Class<?>, ClassNode> classes = new HashMap<>();

    PrimitiveBytecode(Class<?> subject) {
        this.subject = subject;
        for (Class<?> type = subject; type != Object.class; type = type.getSuperclass()) {
            if (subjectClasses.putIfAbsent(Type.getInternalName(type), type) != null) {
                throw unsupported(subject.getName(), "duplicate binary names in class hierarchy");
            }
        }
    }

    Result inspect(Executable executable, Set<Class<? extends Throwable>> rejections) {
        Result result = new Result();
        try {
            for (Class<?> type = subject; type != Object.class; type = type.getSuperclass()) {
                checkClass(type, false);
            }
            inspect(member(executable), new Context(rejections), result);
        } catch (IllegalArgumentException unsupported) {
            result.problems.add(unsupported.getMessage());
        }
        return result;
    }

    Set<Class<?>> inspectedClasses() {
        return Set.copyOf(classes.keySet());
    }

    MethodNode method(Executable executable) {
        return member(executable).method;
    }

    private Member member(Executable executable) {
        if (executable instanceof Method) {
            return resolve(executable.getDeclaringClass(), executable.getName(),
                    Type.getMethodDescriptor((Method) executable), false);
        }
        return resolve(executable.getDeclaringClass(), "<init>",
                Type.getConstructorDescriptor((java.lang.reflect.Constructor<?>) executable), false);
    }

    private void checkClass(Class<?> type, boolean exception) {
        ClassNode node = read(type);
        for (String intf : node.interfaces) {
            if (!(exception && CODE_INTERFACE.equals(intf))) {
                throw unsupported(type.getName(), "unsupported interface " + intf.replace('/', '.'));
            }
        }
        for (MethodNode method : node.methods) {
            if ("<clinit>".equals(method.name)) throw unsupported(type.getName() + ".<clinit>", "class initializer");
        }
    }

    private ClassNode read(Class<?> type) {
        String name = Type.getInternalName(type);
        return classes.computeIfAbsent(type, ignored -> {
            try (InputStream stream = type.getResourceAsStream("/" + name + ".class")) {
                if (stream == null) throw unsupported(type.getName(), "compiled class resource is unavailable");
                ClassNode node = new ClassNode(ASM9);
                new ClassReader(stream).accept(node, ClassReader.SKIP_FRAMES);
                if (!name.equals(node.name)) throw unsupported(type.getName(), "compiled class name mismatch");
                return node;
            } catch (IOException | RuntimeException e) {
                throw unsupported(type.getName(), "could not read compiled class (" + e.getMessage() + ")");
            }
        });
    }

    private Member resolve(Class<?> owner, String name, String descriptor, boolean inherited) {
        for (Class<?> type = owner; type != Object.class && type != null; type = type.getSuperclass()) {
            for (MethodNode method : read(type).methods) {
                if (method.name.equals(name) && method.desc.equals(descriptor)) return new Member(type, method);
            }
            if (!inherited) break;
        }
        throw unsupported(owner.getName() + "." + name + descriptor, "method bytecode is unavailable");
    }

    private void inspect(Member member, Context context, Result result) {
        String location = member.location();
        if (context.done.contains(location)) return;
        if (!context.active.add(location)) throw unsupported(location, "recursive call");
        MethodNode method = member.method;
        if ((method.access & (ACC_NATIVE | ACC_SYNCHRONIZED | ACC_ABSTRACT)) != 0) {
            throw unsupported(location, "native, synchronized or abstract method");
        }
        if (!method.tryCatchBlocks.isEmpty()) throw unsupported(location, "exception handlers");
        boolean exception = !subjectClasses.containsKey(Type.getInternalName(member.owner));
        for (Type argument : Type.getArgumentTypes(method.desc)) {
            if (!primitive(argument) && !(exception && STRING.equals(argument.getDescriptor()))) {
                throw unsupported(location, "reference or floating-point argument");
            }
        }
        Type returnType = Type.getReturnType(method.desc);
        boolean codeGetter = exception && method.name.equals("rejectionCode") && method.desc.equals("()" + STRING);
        if (!primitive(returnType) && returnType.getSort() != Type.VOID && !codeGetter) {
            throw unsupported(location, "reference or floating-point return");
        }
        int index = 0;
        int line = -1;
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof LineNumberNode) line = ((LineNumberNode) insn).line;
            if (insn.getOpcode() >= 0) {
                String at = location + " [instruction " + index + (line >= 0 ? ", line " + line : "") + "]";
                checkInstruction(member, insn, at, context, result, codeGetter);
            }
            index++;
        }
        context.active.remove(location);
        context.done.add(location);
    }

    private void checkInstruction(Member member, AbstractInsnNode insn, String at, Context context, Result result,
                                  boolean codeGetter) {
        int opcode = insn.getOpcode();
        if (SIMPLE.contains(opcode) || (codeGetter && opcode == ARETURN)) return;
        if (insn instanceof LdcInsnNode) {
            Object value = ((LdcInsnNode) insn).cst;
            if (value instanceof Integer || value instanceof Long || value instanceof String) return;
        } else if (insn instanceof JumpInsnNode) {
            if ((opcode >= IFEQ && opcode <= IF_ICMPLE) || opcode == GOTO) {
                forward(member, insn, ((JumpInsnNode) insn).label, at);
                return;
            }
        } else if (insn instanceof TableSwitchInsnNode) {
            TableSwitchInsnNode branch = (TableSwitchInsnNode) insn;
            forward(member, insn, branch.dflt, at);
            for (LabelNode label : branch.labels) forward(member, insn, label, at);
            return;
        } else if (insn instanceof LookupSwitchInsnNode) {
            LookupSwitchInsnNode branch = (LookupSwitchInsnNode) insn;
            forward(member, insn, branch.dflt, at);
            for (LabelNode label : branch.labels) forward(member, insn, label, at);
            return;
        } else if (insn instanceof FieldInsnNode) {
            field(member, (FieldInsnNode) insn, at, result);
            return;
        } else if (insn instanceof MethodInsnNode) {
            call(member, (MethodInsnNode) insn, at, context, result);
            return;
        } else if (opcode == NEW) {
            rejection(member.owner, ((TypeInsnNode) insn).desc, at, context, result);
            return;
        }
        throw unsupported(at, "opcode " + opcode);
    }

    private static void forward(Member member, AbstractInsnNode branch, LabelNode label, String at) {
        if (member.method.instructions.indexOf(label) <= member.method.instructions.indexOf(branch)) {
            throw unsupported(at, "loop or backward branch");
        }
    }

    private void field(Member member, FieldInsnNode access, String at, Result result) {
        if (access.getOpcode() != GETFIELD && access.getOpcode() != PUTFIELD) {
            throw unsupported(at, "static field " + access.owner.replace('/', '.') + "." + access.name);
        }
        Class<?> owner = subjectClasses.get(access.owner);
        if (owner != null && owner != load(member.owner, access.owner, at)) {
            throw unsupported(at, "field owner resolves outside subject hierarchy");
        }
        boolean exception = owner == null;
        if (exception) {
            owner = member.owner;
            while (owner != null && !access.owner.equals(Type.getInternalName(owner))) owner = owner.getSuperclass();
            if (owner == null || owner.getClassLoader() == null) throw unsupported(at, "external field " + access.name);
        }
        for (Class<?> type = owner; type != null && type.getClassLoader() != null; type = type.getSuperclass()) {
            for (FieldNode field : read(type).fields) {
                if (!field.name.equals(access.name) || !field.desc.equals(access.desc)) continue;
                if ((field.access & (ACC_STATIC | ACC_VOLATILE)) != 0
                        || !(primitive(Type.getType(field.desc)) || (exception && STRING.equals(field.desc)
                        && (field.access & ACC_FINAL) != 0))) {
                    throw unsupported(at, "unsupported field " + access.name);
                }
                if (!exception && access.getOpcode() == PUTFIELD) result.writesSubject = true;
                return;
            }
        }
        throw unsupported(at, "unresolved field " + access.name);
    }

    private void call(Member caller, MethodInsnNode call, String at, Context context, Result result) {
        int opcode = call.getOpcode();
        boolean constructor = call.name.equals("<init>");
        if (opcode == INVOKESPECIAL && constructor && call.owner.equals(OBJECT) && call.desc.equals("()V")) return;
        Class<?> owner = subjectClasses.get(call.owner);
        if (owner != null && !call.itf) {
            if (owner != load(caller.owner, call.owner, at)) {
                throw unsupported(at, "method owner resolves outside subject hierarchy");
            }
            // The final subject is the only subject reference a verified method can obtain.
            Member target = resolve(owner, call.name, call.desc, !constructor);
            if (opcode == INVOKEVIRTUAL && (target.method.access & (ACC_PRIVATE | ACC_FINAL)) == 0) {
                Member dispatch = resolve(subject, call.name, call.desc, true);
                if (dispatch.owner != target.owner && ((dispatch.method.access & ACC_PRIVATE) != 0
                        || ((target.method.access & (ACC_PUBLIC | ACC_PROTECTED)) == 0
                        && !samePackageBetween(dispatch.owner, target.owner)))) {
                    throw unsupported(at, "ambiguous virtual dispatch to " + target.location());
                }
                target = dispatch;
            }
            if (opcode == INVOKESPECIAL && !constructor && (target.method.access & ACC_PRIVATE) == 0
                    && owner != caller.owner.getSuperclass()) {
                throw unsupported(at, "non-direct super call to " + target.location());
            }
            try {
                inspect(target, context, result);
            } catch (IllegalArgumentException ex) {
                throw unsupported(at, ex.getMessage());
            }
            return;
        }
        if (opcode == INVOKESPECIAL && constructor) {
            if (TRUSTED_EXCEPTIONS.contains(call.owner) && (call.desc.equals("()V")
                    || call.desc.equals("(" + STRING + ")V"))) return;
            Class<?> type;
            if (call.owner.equals(Type.getInternalName(caller.owner.getSuperclass()))
                    && Throwable.class.isAssignableFrom(caller.owner)) {
                type = caller.owner.getSuperclass();
                checkExceptionType(type, at);
            } else {
                type = rejection(caller.owner, call.owner, at, context, result);
            }
            inspect(resolve(type, call.name, call.desc, false), context, result);
            return;
        }
        throw unsupported(at, "call to " + call.owner.replace('/', '.') + "." + call.name + call.desc);
    }

    private static boolean samePackageBetween(Class<?> derived, Class<?> base) {
        for (Class<?> type = derived; type != base; type = type.getSuperclass()) {
            if (type.getClassLoader() != base.getClassLoader() || !type.getPackageName().equals(base.getPackageName())) {
                return false;
            }
        }
        return true;
    }

    private static Class<?> load(Class<?> caller, String name, String at) {
        try {
            return Class.forName(name.replace('/', '.'), false, caller.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            throw unsupported(at, "unavailable referenced type " + name.replace('/', '.'));
        }
    }

    private Class<?> rejection(Class<?> caller, String name, String at, Context context, Result result) {
        Class<?> type = load(caller, name, at);
        if (context.rejections.stream().noneMatch(rule -> rule.isAssignableFrom(type))) {
            throw unsupported(at, "allocation of unrecognized rejection " + type.getName());
        }
        if (context.checkedRejections.add(type) && !TRUSTED_EXCEPTIONS.contains(name)) {
            for (Class<?> parent = type; !TRUSTED_EXCEPTIONS.contains(Type.getInternalName(parent));
                 parent = parent.getSuperclass()) checkExceptionType(parent, at);
            if (SaulRejectionCode.class.isAssignableFrom(type)) {
                inspect(resolve(type, "rejectionCode", "()" + STRING, true), context, result);
            }
        }
        return type;
    }

    private void checkExceptionType(Class<?> type, String at) {
        if (!RuntimeException.class.isAssignableFrom(type) || type.getClassLoader() == null) {
            throw unsupported(at, "unsupported rejection superclass " + type.getName());
        }
        checkClass(type, true);
        for (MethodNode method : read(type).methods) {
            if (!method.name.equals("<init>") && !(method.name.equals("rejectionCode")
                    && method.desc.equals("()" + STRING))) {
                throw unsupported(at, "unsupported rejection method " + type.getName() + "." + method.name);
            }
        }
    }

    private static boolean primitive(Type type) {
        return type.getSort() >= Type.BOOLEAN && type.getSort() <= Type.INT || type.getSort() == Type.LONG;
    }

    private static IllegalArgumentException unsupported(String at, String reason) {
        return new IllegalArgumentException(at + ": " + reason);
    }

    static final class Result {
        final List<String> problems = new ArrayList<>();
        boolean writesSubject;
    }

    private static final class Context {
        final Set<Class<? extends Throwable>> rejections;
        final Set<Class<?>> checkedRejections = new HashSet<>();
        final Set<String> active = new HashSet<>();
        final Set<String> done = new HashSet<>();

        Context(Set<Class<? extends Throwable>> rejections) { this.rejections = rejections; }
    }

    private static final class Member {
        final Class<?> owner;
        final MethodNode method;

        Member(Class<?> owner, MethodNode method) {
            this.owner = owner;
            this.method = method;
        }

        String location() { return owner.getName() + "." + method.name + method.desc; }
    }
}
