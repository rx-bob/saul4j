package dev.saul4j.internal;

public final class JniBackend implements NativeBackend {
    public JniBackend() {
        NativeLibraries.loadJni();
    }

    @Override public native long bundleCompile(byte[] lawsName, byte[] lawsSource, byte[] proofName, byte[] proofSource);
    @Override public native byte[] bundleVerify(long bundle);
    @Override public native long finiteTuplesStart(byte[] domain);
    @Override public native byte[] finiteTuplesNext(long tuples);
    @Override public native void finiteTuplesFree(long tuples);
    @Override public native long frontierStart(int maxStates, long maxWork);
    @Override public native boolean frontierReserve(long frontier, long amount);
    @Override public native byte[] frontierVisit(long frontier, long parent, byte[] input, byte[] modelKey, byte[] hostKey);
    @Override public native long frontierNext(long frontier);
    @Override public native byte[] frontierPath(long frontier, long node);
    @Override public native void frontierFree(long frontier);
    @Override public native byte[] machineDescribe(long bundle, byte[] machine);
    @Override public native byte[] modelRender(byte[] request);
    @Override public native byte[] machineExportObligations(long bundle, byte[] machine, int version);
    @Override public native byte[] machineInit(long bundle, byte[] machine, byte[] args);
    @Override public native byte[] machineStep(long bundle, byte[] machine, byte[] state, byte[] action);
    @Override public native byte[] machineValidateTrace(long bundle, byte[] machine, byte[] trace);
    @Override public native byte[] machineGenerateTraces(long bundle, byte[] machine, long seed, int count, int maxSteps);
    @Override public native long replayStart(long bundle, byte[] machine);
    @Override public native long coverageStart(long bundle, byte[] machine);
    @Override public native long replayStartCovered(long coverage, int purpose);
    @Override public native byte[] coverageReportRequired(long coverage, byte[] required);
    @Override public native byte[] coverageSearch(long coverage, byte[] request);
    @Override public native void coverageFree(long coverage);
    @Override public native byte[] replayBeginInit(long replay, byte[] args);
    @Override public native byte[] replayFinishInit(long replay, byte[] observation);
    @Override public native byte[] replayBeginAction(long replay, byte[] action);
    @Override public native byte[] replayFinishAction(long replay, byte[] observation);
    @Override public native byte[] replayWorldRead(long replay, byte[] field);
    @Override public native byte[] replayApplyEnvironment(long replay, byte[] action);
    @Override public native byte[] replayCallEffect(long replay, byte[] effect);
    @Override public native byte[] replayNextAction(long replay, long seed);
    @Override public native void replayFree(long replay);
    @Override public native long shrinkerStart(long bundle, byte[] machine, byte[] failingTrace);
    @Override public native byte[] shrinkerNext(long shrinker);
    @Override public native void shrinkerReport(long shrinker, boolean stillFailing);
    @Override public native byte[] shrinkerBest(long shrinker);
    @Override public native void shrinkerFree(long shrinker);
    @Override public native void bundleFree(long bundle);
}
