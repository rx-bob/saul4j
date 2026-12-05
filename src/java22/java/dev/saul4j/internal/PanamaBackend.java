package dev.saul4j.internal;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

final class PanamaBackend implements NativeBackend {
    private static final ValueLayout SIZE_T = Linker.nativeLinker().canonicalLayouts()
            .get("size_t") instanceof ValueLayout size ? size : ValueLayout.JAVA_LONG;
    private static final MemoryLayout BYTES = MemoryLayout.structLayout(ValueLayout.ADDRESS, SIZE_T);
    private static final long LENGTH_OFFSET = ValueLayout.ADDRESS.byteSize();

    private static final class Functions {
        static final Linker LINKER = Linker.nativeLinker();
        static final SymbolLookup LIBRARY = SymbolLookup.libraryLookup(NativeLibraries.resolve("saul"), Arena.global());
        static final MethodHandle COMPILE = bind("bundle_compile", FunctionDescriptor.of(
                ValueLayout.ADDRESS, BYTES, BYTES, BYTES, BYTES));
        static final MethodHandle VERIFY = result("bundle_verify", ValueLayout.ADDRESS);
        static final MethodHandle DESCRIBE = result("machine_describe", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle INIT = result("machine_init", ValueLayout.ADDRESS, BYTES, BYTES);
        static final MethodHandle STEP = result("machine_step", ValueLayout.ADDRESS, BYTES, BYTES, BYTES);
        static final MethodHandle VALIDATE_TRACE = result("machine_validate_trace", ValueLayout.ADDRESS, BYTES, BYTES);
        static final MethodHandle TRACES = result("machine_generate_traces",
                ValueLayout.ADDRESS, BYTES, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
        static final MethodHandle REPLAY_START = bind("replay_start",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, BYTES));
        static final MethodHandle COVERAGE_START = bind("coverage_start",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, BYTES));
        static final MethodHandle COVERED_REPLAY_START = bind("replay_start_covered",
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
        static final MethodHandle COVERAGE_REPORT = result("coverage_report_required", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle COVERAGE_SEARCH = result("coverage_search", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle COVERAGE_FREE = bind("coverage_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        static final MethodHandle BEGIN_INIT = result("replay_begin_init", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle FINISH_INIT = result("replay_finish_init", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle BEGIN_ACTION = result("replay_begin_action", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle FINISH_ACTION = result("replay_finish_action", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle WORLD_READ = result("replay_world_read", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle APPLY_ENVIRONMENT = result("replay_apply_environment", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle CALL_EFFECT = result("replay_call_effect", ValueLayout.ADDRESS, BYTES);
        static final MethodHandle NEXT_ACTION = result("replay_next_action", ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
        static final MethodHandle FREE_REPLAY = bind("replay_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        static final MethodHandle START = bind("shrinker_start", FunctionDescriptor.of(ValueLayout.ADDRESS,
                ValueLayout.ADDRESS, BYTES, BYTES));
        static final MethodHandle NEXT = result("shrinker_next", ValueLayout.ADDRESS);
        static final MethodHandle REPORT = bind("shrinker_report",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
        static final MethodHandle BEST = result("shrinker_best", ValueLayout.ADDRESS);
        static final MethodHandle FREE_SHRINKER = bind("shrinker_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
        static final MethodHandle FREE_BYTES = bind("bytes_free", FunctionDescriptor.ofVoid(BYTES));
        static final MethodHandle FREE_BUNDLE = bind("bundle_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));

        static MethodHandle result(String name, MemoryLayout... arguments) {
            return bind(name, FunctionDescriptor.of(BYTES, arguments));
        }

        static MethodHandle bind(String name, FunctionDescriptor signature) {
            return LINKER.downcallHandle(LIBRARY.find("saul_" + name).orElseThrow(), signature);
        }
    }

    // Bind the additive entry point only when requested, preserving native replay
    // against libraries that predate symbolic verification.
    private static final class ObligationFunctions {
        static final MethodHandle EXPORT = Functions.LIBRARY.find("saul_machine_export_obligations")
                .map(address -> Functions.LINKER.downcallHandle(address, FunctionDescriptor.of(
                        BYTES, ValueLayout.ADDRESS, BYTES, ValueLayout.JAVA_INT)))
                .orElse(null);
    }

    private static final class ModelFunctions {
        static final MethodHandle RENDER = Functions.LIBRARY.find("saul_model_render")
                .map(address -> Functions.LINKER.downcallHandle(address, FunctionDescriptor.of(BYTES, BYTES)))
                .orElse(null);
    }

    private static final class TupleFunctions {
        static final MethodHandle START = Functions.bind("finite_tuples_start", FunctionDescriptor.of(ValueLayout.ADDRESS, BYTES));
        static final MethodHandle NEXT = Functions.result("finite_tuples_next", ValueLayout.ADDRESS);
        static final MethodHandle FREE = Functions.bind("finite_tuples_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    }

    private static final class FrontierFunctions {
        static final MethodHandle START = Functions.bind("frontier_start", FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        static final MethodHandle RESERVE = Functions.bind("frontier_reserve", FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
        static final MethodHandle VISIT = Functions.result("frontier_visit", ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, BYTES, BYTES, BYTES);
        static final MethodHandle NEXT = Functions.bind("frontier_next", FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
        static final MethodHandle PATH = Functions.result("frontier_path", ValueLayout.ADDRESS, ValueLayout.JAVA_LONG);
        static final MethodHandle FREE = Functions.bind("frontier_free", FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    }

    private static Object invoke(MethodHandle method, Object... args) {
        try {
            return method.invokeWithArguments(args);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("libsaul downcall failed", failure);
        }
    }

    private static MemorySegment bytes(Arena arena, byte[] input) {
        MemorySegment slice = arena.allocate(BYTES);
        if (input != null) {
            MemorySegment data = arena.allocate(Math.max(1, input.length));
            data.copyFrom(MemorySegment.ofArray(input));
            slice.set(ValueLayout.ADDRESS, 0, data);
            if (SIZE_T instanceof ValueLayout.OfLong large) {
                slice.set(large, LENGTH_OFFSET, input.length);
            } else {
                slice.set((ValueLayout.OfInt) SIZE_T, LENGTH_OFFSET, input.length);
            }
        }
        return slice;
    }

    private static byte[] copy(MemorySegment output) {
        try {
            long length = SIZE_T instanceof ValueLayout.OfLong large
                    ? output.get(large, LENGTH_OFFSET)
                    : Integer.toUnsignedLong(output.get((ValueLayout.OfInt) SIZE_T, LENGTH_OFFSET));
            if (length == 0) return new byte[0];
            if (length < 0 || length > Integer.MAX_VALUE) {
                throw new OutOfMemoryError("libsaul output exceeds Java array size");
            }
            return output.get(ValueLayout.ADDRESS, 0).reinterpret(length).toArray(ValueLayout.JAVA_BYTE);
        } finally {
            invoke(Functions.FREE_BYTES, output);
        }
    }

    @Override public long bundleCompile(byte[] lawsName, byte[] lawsSource, byte[] proofName, byte[] proofSource) {
        try (Arena arena = Arena.ofConfined()) {
            return ((MemorySegment) invoke(Functions.COMPILE, bytes(arena, lawsName), bytes(arena, lawsSource),
                    bytes(arena, proofName), bytes(arena, proofSource))).address();
        }
    }

    @Override public byte[] bundleVerify(long bundle) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.VERIFY, arena, MemorySegment.ofAddress(bundle)));
        }
    }

    @Override public long finiteTuplesStart(byte[] domain) {
        try (Arena arena = Arena.ofConfined()) {
            return ((MemorySegment) invoke(TupleFunctions.START, bytes(arena, domain))).address();
        }
    }
    @Override public byte[] finiteTuplesNext(long tuples) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(TupleFunctions.NEXT, arena, MemorySegment.ofAddress(tuples)));
        }
    }
    @Override public void finiteTuplesFree(long tuples) {
        invoke(TupleFunctions.FREE, MemorySegment.ofAddress(tuples));
    }

    @Override public long frontierStart(int maxStates, long maxWork) {
        if (maxStates < 0 || maxWork < 0) throw new IllegalArgumentException("negative frontier limits");
        return ((MemorySegment) invoke(FrontierFunctions.START, maxStates, maxWork)).address();
    }
    @Override public boolean frontierReserve(long frontier, long amount) {
        if (amount < 0) throw new IllegalArgumentException("negative work");
        return (boolean) invoke(FrontierFunctions.RESERVE, MemorySegment.ofAddress(frontier), amount);
    }
    @Override public byte[] frontierVisit(long frontier, long parent, byte[] input, byte[] modelKey, byte[] hostKey) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(FrontierFunctions.VISIT, arena, MemorySegment.ofAddress(frontier), parent,
                    bytes(arena, input), bytes(arena, modelKey), bytes(arena, hostKey)));
        }
    }
    @Override public long frontierNext(long frontier) {
        return (long) invoke(FrontierFunctions.NEXT, MemorySegment.ofAddress(frontier));
    }
    @Override public byte[] frontierPath(long frontier, long node) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(FrontierFunctions.PATH, arena, MemorySegment.ofAddress(frontier), node));
        }
    }
    @Override public void frontierFree(long frontier) {
        invoke(FrontierFunctions.FREE, MemorySegment.ofAddress(frontier));
    }

    @Override public byte[] machineDescribe(long bundle, byte[] machine) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.DESCRIBE, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine)));
        }
    }

    @Override public byte[] modelRender(byte[] request) {
        MethodHandle render = ModelFunctions.RENDER;
        if (render == null) throw new UnsatisfiedLinkError("saul_model_render");
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(render, arena, bytes(arena, request)));
        }
    }

    @Override public byte[] machineExportObligations(long bundle, byte[] machine, int version) {
        MethodHandle export = ObligationFunctions.EXPORT;
        if (export == null) throw new UnsatisfiedLinkError("saul_machine_export_obligations");
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(export, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), version));
        }
    }

    @Override public byte[] machineInit(long bundle, byte[] machine, byte[] args) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.INIT, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), bytes(arena, args)));
        }
    }

    @Override public byte[] machineStep(long bundle, byte[] machine, byte[] state, byte[] action) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.STEP, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), bytes(arena, state), bytes(arena, action)));
        }
    }

    @Override public byte[] machineValidateTrace(long bundle, byte[] machine, byte[] trace) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.VALIDATE_TRACE, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), bytes(arena, trace)));
        }
    }

    @Override public byte[] machineGenerateTraces(long bundle, byte[] machine, long seed, int count, int maxSteps) {
        if (count < 0 || maxSteps < 0) throw new IllegalArgumentException("negative trace count or length");
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.TRACES, arena, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), seed, count, maxSteps));
        }
    }

    @Override public long replayStart(long bundle, byte[] machine) {
        try (Arena arena = Arena.ofConfined()) {
            return ((MemorySegment) invoke(Functions.REPLAY_START, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine))).address();
        }
    }

    @Override public long coverageStart(long bundle, byte[] machine) {
        try (Arena arena = Arena.ofConfined()) {
            return ((MemorySegment) invoke(Functions.COVERAGE_START, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine))).address();
        }
    }

    @Override public long replayStartCovered(long coverage, int purpose) {
        return ((MemorySegment) invoke(Functions.COVERED_REPLAY_START, MemorySegment.ofAddress(coverage), purpose)).address();
    }

    @Override public byte[] coverageReportRequired(long coverage, byte[] required) {
        return replayCall(Functions.COVERAGE_REPORT, coverage, required);
    }

    @Override public byte[] coverageSearch(long coverage, byte[] request) {
        return replayCall(Functions.COVERAGE_SEARCH, coverage, request);
    }

    @Override public void coverageFree(long coverage) {
        invoke(Functions.COVERAGE_FREE, MemorySegment.ofAddress(coverage));
    }

    @Override public byte[] replayBeginInit(long replay, byte[] args) {
        return replayCall(Functions.BEGIN_INIT, replay, args);
    }

    @Override public byte[] replayFinishInit(long replay, byte[] observation) {
        return replayCall(Functions.FINISH_INIT, replay, observation);
    }

    @Override public byte[] replayBeginAction(long replay, byte[] action) {
        return replayCall(Functions.BEGIN_ACTION, replay, action);
    }

    @Override public byte[] replayFinishAction(long replay, byte[] observation) {
        return replayCall(Functions.FINISH_ACTION, replay, observation);
    }

    @Override public byte[] replayWorldRead(long replay, byte[] field) {
        return replayCall(Functions.WORLD_READ, replay, field);
    }

    @Override public byte[] replayApplyEnvironment(long replay, byte[] action) {
        return replayCall(Functions.APPLY_ENVIRONMENT, replay, action);
    }

    @Override public byte[] replayCallEffect(long replay, byte[] effect) {
        return replayCall(Functions.CALL_EFFECT, replay, effect);
    }

    @Override public byte[] replayNextAction(long replay, long seed) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.NEXT_ACTION, arena, MemorySegment.ofAddress(replay), seed));
        }
    }

    private static byte[] replayCall(MethodHandle operation, long replay, byte[] input) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(operation, arena, MemorySegment.ofAddress(replay), bytes(arena, input)));
        }
    }

    @Override public void replayFree(long replay) {
        invoke(Functions.FREE_REPLAY, MemorySegment.ofAddress(replay));
    }

    @Override public long shrinkerStart(long bundle, byte[] machine, byte[] failingTrace) {
        try (Arena arena = Arena.ofConfined()) {
            return ((MemorySegment) invoke(Functions.START, MemorySegment.ofAddress(bundle),
                    bytes(arena, machine), bytes(arena, failingTrace))).address();
        }
    }

    @Override public byte[] shrinkerNext(long shrinker) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.NEXT, arena, MemorySegment.ofAddress(shrinker)));
        }
    }

    @Override public void shrinkerReport(long shrinker, boolean stillFailing) {
        invoke(Functions.REPORT, MemorySegment.ofAddress(shrinker), stillFailing);
    }

    @Override public byte[] shrinkerBest(long shrinker) {
        try (Arena arena = Arena.ofConfined()) {
            return copy((MemorySegment) invoke(Functions.BEST, arena, MemorySegment.ofAddress(shrinker)));
        }
    }

    @Override public void shrinkerFree(long shrinker) {
        invoke(Functions.FREE_SHRINKER, MemorySegment.ofAddress(shrinker));
    }

    @Override public void bundleFree(long bundle) {
        invoke(Functions.FREE_BUNDLE, MemorySegment.ofAddress(bundle));
    }
}
