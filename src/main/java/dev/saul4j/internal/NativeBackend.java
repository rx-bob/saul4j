package dev.saul4j.internal;

/** Raw UTF-8 bridge. Callers own bundle and shrinker handles. */
public interface NativeBackend {
    long bundleCompile(byte[] lawsName, byte[] lawsSource, byte[] proofName, byte[] proofSource);
    byte[] bundleVerify(long bundle);
    byte[] machineInit(long bundle, byte[] machine, byte[] args);
    byte[] machineStep(long bundle, byte[] machine, byte[] state, byte[] action);
    byte[] machineGenerateTraces(long bundle, byte[] machine, long seed, int count, int maxSteps);
    long shrinkerStart(long bundle, byte[] machine, byte[] failingTrace);
    byte[] shrinkerNext(long shrinker);
    void shrinkerReport(long shrinker, boolean stillFailing);
    byte[] shrinkerBest(long shrinker);
    void shrinkerFree(long shrinker);
    void bundleFree(long bundle);
}
