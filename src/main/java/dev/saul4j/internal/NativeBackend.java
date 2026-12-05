package dev.saul4j.internal;

/** Raw UTF-8 bridge. Callers own bundle, replay, and shrinker handles. */
public interface NativeBackend {
    long bundleCompile(byte[] lawsName, byte[] lawsSource, byte[] proofName, byte[] proofSource);
    byte[] bundleVerify(long bundle);
    long finiteTuplesStart(byte[] domain);
    byte[] finiteTuplesNext(long tuples);
    void finiteTuplesFree(long tuples);
    long frontierStart(int maxStates, long maxWork);
    boolean frontierReserve(long frontier, long amount);
    byte[] frontierVisit(long frontier, long parent, byte[] input, byte[] modelKey, byte[] hostKey);
    long frontierNext(long frontier);
    byte[] frontierPath(long frontier, long node);
    void frontierFree(long frontier);
    byte[] machineDescribe(long bundle, byte[] machine);
    byte[] modelRender(byte[] request);
    byte[] machineExportObligations(long bundle, byte[] machine, int version);
    byte[] machineInit(long bundle, byte[] machine, byte[] args);
    byte[] machineStep(long bundle, byte[] machine, byte[] state, byte[] action);
    byte[] machineValidateTrace(long bundle, byte[] machine, byte[] trace);
    byte[] machineGenerateTraces(long bundle, byte[] machine, long seed, int count, int maxSteps);
    long replayStart(long bundle, byte[] machine);
    long coverageStart(long bundle, byte[] machine);
    long replayStartCovered(long coverage, int purpose);
    byte[] coverageReportRequired(long coverage, byte[] required);
    byte[] coverageSearch(long coverage, byte[] request);
    void coverageFree(long coverage);
    byte[] replayBeginInit(long replay, byte[] args);
    byte[] replayFinishInit(long replay, byte[] observation);
    byte[] replayBeginAction(long replay, byte[] action);
    byte[] replayFinishAction(long replay, byte[] observation);
    byte[] replayWorldRead(long replay, byte[] field);
    byte[] replayApplyEnvironment(long replay, byte[] action);
    byte[] replayCallEffect(long replay, byte[] effect);
    byte[] replayNextAction(long replay, long seed);
    void replayFree(long replay);
    long shrinkerStart(long bundle, byte[] machine, byte[] failingTrace);
    byte[] shrinkerNext(long shrinker);
    void shrinkerReport(long shrinker, boolean stillFailing);
    byte[] shrinkerBest(long shrinker);
    void shrinkerFree(long shrinker);
    void bundleFree(long bundle);
}
