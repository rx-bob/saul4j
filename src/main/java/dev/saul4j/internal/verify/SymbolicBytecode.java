package dev.saul4j.internal.verify;

import dev.saul4j.SaulContract;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.*;

/** Symbolic JVM for an already inspected acyclic method. Integral JVM stack values are SMT Ints. */
final class SymbolicBytecode implements Opcodes {
    private static final Set<String> SIMPLE_REJECTIONS = Set.of("java/lang/RuntimeException",
            "java/lang/IllegalArgumentException", "java/lang/IllegalStateException");

    static final class Exit {
        final String path, status, reason;
        final Map<Field, String> fields;
        Exit(Frame frame, String status, String reason) {
            path = frame.path;
            fields = new LinkedHashMap<>(frame.fields);
            this.status = status;
            this.reason = reason;
        }
    }

    private static final class NewException {
        final String owner;
        NewException(String owner) { this.owner = owner; }
    }

    private static final Object THIS = new Object();
    private static final class Frame {
        int pc;
        String path = "true";
        final Map<Integer, Object> locals = new HashMap<>();
        final List<Object> stack = new ArrayList<>();
        final Map<Field, String> fields = new LinkedHashMap<>();
        Frame() {}
        Frame(Frame source) {
            pc = source.pc;
            path = source.path;
            locals.putAll(source.locals);
            stack.addAll(source.stack);
            fields.putAll(source.fields);
        }
        Object pop() { return stack.remove(stack.size() - 1); }
        String number() { return (String) pop(); }
        void push(Object v) { stack.add(v); }
        void receiver() {
            if (pop() != THIS) throw new IllegalArgumentException("field receiver differs from subject");
        }
    }

    private final Smt smt;
    private final ExecutionProfile profile;
    private final VerificationSubject subject;
    private final String action;
    private final SaulContract contract;
    private final Deque<Frame> work = new ArrayDeque<>();
    private final List<Exit> exits = new ArrayList<>();

    SymbolicBytecode(Smt smt, ExecutionProfile profile, VerificationSubject subject, String action) {
        this.smt = smt;
        this.profile = profile;
        this.subject = subject;
        this.action = action;
        this.contract = subject.bindingType().getAnnotation(SaulContract.class);
    }

    List<Exit> execute(Map<Field, String> initial, List<SymbolicModel.Scalar> args) {
        Executable executable = action == null ? subject.constructor() : subject.actions().get(action);
        MethodNode method = profile.method(executable);
        Frame root = new Frame();
        root.fields.putAll(initial);
        root.locals.put(0, THIS);
        int slot = 1;
        for (int i = 0; i < args.size(); i++) {
            SymbolicModel.Scalar arg = args.get(i);
            root.locals.put(slot, arg.sort.equals("Bool") ? smt.term("Int", "ite", arg.term, "1", "0") : arg.term);
            slot += executable.getParameterTypes()[i] == long.class ? 2 : 1;
        }
        work.add(root);
        AbstractInsnNode[] instructions = method.instructions.toArray();
        int remaining = 100_000;
        while (!work.isEmpty()) {
            Frame frame = work.removeLast();
            while (frame.pc < instructions.length) {
                if (--remaining < 0) throw new IllegalArgumentException("symbolic instruction budget exhausted in " + executable);
                AbstractInsnNode insn = instructions[frame.pc++];
                int op = insn.getOpcode();
                if (op < 0 || op == NOP) continue;
                if (insn instanceof JumpInsnNode) {
                    int target = method.instructions.indexOf(((JumpInsnNode) insn).label);
                    if (target < frame.pc) throw unsupported(executable, frame.pc, op);
                    if (op == GOTO) { frame.pc = target; continue; }
                    String rhs = op >= IF_ICMPEQ && op <= IF_ICMPLE ? frame.number() : "0";
                    String test = smt.term("Bool", comparison(op), frame.number(), rhs);
                    Frame taken = new Frame(frame);
                    taken.pc = target;
                    taken.path = smt.and(frame.path, test);
                    work.add(taken);
                    frame.path = smt.and(frame.path, smt.not(test));
                    continue;
                }
                switch (op) {
                    case ICONST_M1: case ICONST_0: case ICONST_1: case ICONST_2:
                    case ICONST_3: case ICONST_4: case ICONST_5: frame.push(Smt.integer(op - ICONST_0)); break;
                    case LCONST_0: case LCONST_1: frame.push(Smt.integer(op - LCONST_0)); break;
                    case BIPUSH: case SIPUSH: frame.push(Smt.integer(((IntInsnNode) insn).operand)); break;
                    case LDC: {
                        Object value = ((LdcInsnNode) insn).cst;
                        if (value instanceof Integer || value instanceof Long) frame.push(Smt.integer(value));
                        else if (value instanceof String) frame.push(value);
                        else throw unsupported(executable, frame.pc, op);
                        break;
                    }
                    case ALOAD: case ILOAD: case LLOAD: frame.push(frame.locals.get(((VarInsnNode) insn).var)); break;
                    case ASTORE: case ISTORE: case LSTORE: frame.locals.put(((VarInsnNode) insn).var, frame.pop()); break;
                    case DUP: frame.push(frame.stack.get(frame.stack.size() - 1)); break;
                    case POP: frame.pop(); break;
                    case GETFIELD: {
                        Field field = field((FieldInsnNode) insn);
                        frame.receiver();
                        frame.push(frame.fields.get(field));
                        break;
                    }
                    case PUTFIELD: {
                        Field field = field((FieldInsnNode) insn);
                        String value = frame.number();
                        frame.receiver();
                        frame.fields.put(field, narrow(field.getType(), value));
                        break;
                    }
                    case IINC: {
                        IincInsnNode increment = (IincInsnNode) insn;
                        String value = smt.term("Int", "+", (String) frame.locals.get(increment.var), Smt.integer(increment.incr));
                        frame.locals.put(increment.var, wrap(32, value));
                        break;
                    }
                    case IADD: case LADD: case ISUB: case LSUB: case IMUL: case LMUL: {
                        String rhs = frame.number(), lhs = frame.number();
                        String operator = op == IADD || op == LADD ? "+" : op == ISUB || op == LSUB ? "-" : "*";
                        frame.push(wrap(op == IADD || op == ISUB || op == IMUL ? 32 : 64,
                                smt.term("Int", operator, lhs, rhs)));
                        break;
                    }
                    case INEG: case LNEG:
                        frame.push(wrap(op == INEG ? 32 : 64, smt.term("Int", "-", frame.number()))); break;
                    case I2L: break;
                    case L2I: frame.push(wrap(32, frame.number())); break;
                    case I2B: frame.push(wrap(8, frame.number())); break;
                    case I2S: frame.push(wrap(16, frame.number())); break;
                    case I2C: frame.push(smt.term("Int", "mod", frame.number(), "65536")); break;
                    case LCMP: {
                        String rhs = frame.number(), lhs = frame.number();
                        String ge = smt.term("Int", "ite", smt.term("Bool", "=", lhs, rhs), "0", "1");
                        frame.push(smt.term("Int", "ite", smt.term("Bool", "<", lhs, rhs), "(- 1)", ge));
                        break;
                    }
                    case NEW: {
                        String owner = ((TypeInsnNode) insn).desc;
                        if (!SIMPLE_REJECTIONS.contains(owner)) {
                            throw new IllegalArgumentException("unsupported symbolic rejection constructor " + owner
                                    + " at " + executable + " instruction " + (frame.pc - 1));
                        }
                        frame.push(new NewException(owner));
                        break;
                    }
                    case INVOKESPECIAL: {
                        MethodInsnNode call = (MethodInsnNode) insn;
                        if (!call.name.equals("<init>") || !(call.desc.equals("()V") || call.desc.equals("(Ljava/lang/String;)V"))) {
                            throw unsupported(executable, frame.pc, op);
                        }
                        if (Type.getArgumentTypes(call.desc).length == 1) frame.pop();
                        Object instance = frame.pop();
                        if (!(instance == THIS && call.owner.equals("java/lang/Object")
                                || instance instanceof NewException && ((NewException) instance).owner.equals(call.owner))) {
                            throw unsupported(executable, frame.pc, op);
                        }
                        break;
                    }
                    case ATHROW: {
                        NewException failure = (NewException) frame.pop();
                        exits.add(exception(frame, failure.owner));
                        break;
                    }
                    case RETURN: exits.add(new Exit(frame, "accepted", null)); break;
                    case IRETURN: {
                        if (action == null) throw unsupported(executable, frame.pc, op);
                        String accepted = smt.term("Bool", "distinct", narrow(boolean.class, frame.number()), "0");
                        Frame yes = new Frame(frame);
                        yes.path = smt.and(frame.path, accepted);
                        exits.add(new Exit(yes, "accepted", null));
                        frame.path = smt.and(frame.path, smt.not(accepted));
                        exits.add(new Exit(frame, "rejected", falseReason()));
                        break;
                    }
                    default: throw unsupported(executable, frame.pc, op);
                }
                if (op == ATHROW || op == RETURN || op == IRETURN) break;
            }
        }
        if (exits.isEmpty()) throw new IllegalArgumentException("method has no supported exits");
        return exits;
    }

    private static IllegalArgumentException unsupported(Executable method, int pc, int opcode) {
        return new IllegalArgumentException("unsupported symbolic opcode " + opcode + " at " + method + " instruction " + (pc - 1));
    }

    private String narrow(Class<?> field, String value) {
        if (field == byte.class) return wrap(8, value);
        if (field == short.class) return wrap(16, value);
        if (field == char.class) return smt.term("Int", "mod", value, "65536");
        if (field == boolean.class) return smt.term("Int", "mod", value, "2");
        return value;
    }

    private String wrap(int bits, String value) {
        BigInteger half = BigInteger.ONE.shiftLeft(bits - 1);
        String shifted = smt.term("Int", "+", value, half.toString());
        String residue = smt.term("Int", "mod", shifted, half.shiftLeft(1).toString());
        return smt.term("Int", "-", residue, half.toString());
    }

    private static String comparison(int op) {
        switch (op) {
            case IFEQ: case IF_ICMPEQ: return "=";
            case IFNE: case IF_ICMPNE: return "distinct";
            case IFLT: case IF_ICMPLT: return "<";
            case IFLE: case IF_ICMPLE: return "<=";
            case IFGT: case IF_ICMPGT: return ">";
            case IFGE: case IF_ICMPGE: return ">=";
            default: throw new IllegalArgumentException("unsupported JVM comparison " + op);
        }
    }

    private Field field(FieldInsnNode access) {
        Class<?> c = subject.subjectType();
        while (c != null && !Type.getInternalName(c).equals(access.owner)) c = c.getSuperclass();
        for (; c != null; c = c.getSuperclass()) {
            for (Field f : profile.concreteFields()) {
                if (f.getDeclaringClass() == c && f.getName().equals(access.name)
                        && Type.getDescriptor(f.getType()).equals(access.desc)) return f;
            }
        }
        throw new IllegalArgumentException("unresolved JVM field " + access.owner + "." + access.name);
    }

    private String falseReason() {
        if (contract != null) for (SaulContract.Rejection rule : contract.rejections()) {
            if (rule.action().equals(action) && rule.source() == SaulContract.RejectionSource.FALSE_RETURN) return rule.reason();
        }
        return null;
    }

    private Exit exception(Frame state, String owner) {
        Class<?> type;
        try {
            type = Class.forName(owner.replace('/', '.'), false, subject.subjectType().getClassLoader());
        } catch (ClassNotFoundException failure) {
            throw new IllegalArgumentException("unresolved JVM exception " + owner, failure);
        }
        if (contract != null) {
            for (SaulContract.Rejection rule : contract.rejections()) {
                if (rule.action().equals(action == null ? "" : action) && rule.source() == SaulContract.RejectionSource.EXCEPTION
                        && rule.exception().isAssignableFrom(type)) {
                    if (!rule.code().isEmpty()) throw new IllegalArgumentException("symbolic coded rejection " + owner);
                    return new Exit(state, "rejected", rule.reason());
                }
            }
            for (Class<?> rejected : contract.rejectedExceptions()) {
                if (rejected.isAssignableFrom(type)) return new Exit(state, "rejected", null);
            }
        }
        return new Exit(state, "host_crash", null);
    }
}
