package dev.saul4j;

import java.util.Objects;

/** Classpath resources and machine selected when generating an adapter. */
public final class SaulContractDescriptor {
    private final String machine;
    private final String laws;
    private final String proof;

    public SaulContractDescriptor(String machine, String laws, String proof) {
        this.machine = Objects.requireNonNull(machine);
        this.laws = Objects.requireNonNull(laws);
        this.proof = proof;
    }

    public String getMachine() { return machine; }
    public String getLaws() { return laws; }
    public String getProof() { return proof; }
}
