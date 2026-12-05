package dev.saul4j.gradle;

import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;
import org.gradle.api.provider.MapProperty;

public abstract class SaulExtension {
    private final NamedDomainObjectContainer<Contract> contracts;

    private final NamedDomainObjectContainer<Verification> verifications;

    @Inject
    public SaulExtension(ObjectFactory objects) {
        contracts = objects.domainObjectContainer(Contract.class, name -> {
            Contract contract = objects.newInstance(Contract.class, name);
            contract.getMachine().convention(name);
            return contract;
        });
        verifications = objects.domainObjectContainer(Verification.class, name -> {
            Verification binding = objects.newInstance(Verification.class, name);
            binding.getContract().convention(name);
            binding.getBindingClass().convention(binding.getSubjectClass());
            binding.getEngine().convention("both");
            binding.getSolver().convention("z3");
            binding.getTimeoutMillis().convention(10000);
            binding.getMaxStates().convention(10000);
            binding.getMaxWork().convention(100000L);
            binding.getRestrictions().convention(java.util.Map.of());
            binding.getBounded().convention(false);
            return binding;
        });
    }

    public abstract DirectoryProperty getResourceRoot();
    public abstract Property<String> getPackageName();
    public abstract Property<String> getNumericMode();
    public abstract Property<Boolean> getExcludeGeneratedFromAnalysis();

    public NamedDomainObjectContainer<Contract> getContracts() {
        return contracts;
    }

    public void contracts(Action<? super NamedDomainObjectContainer<Contract>> action) {
        action.execute(contracts);
    }

    public NamedDomainObjectContainer<Verification> getVerifications() { return verifications; }

    public void verifications(Action<? super NamedDomainObjectContainer<Verification>> action) {
        action.execute(verifications);
    }

    public abstract static class Verification {
        private final String name;
        @Inject public Verification(String name) { this.name = name; }
        public String getName() { return name; }
        public abstract Property<String> getContract();
        public abstract Property<String> getSubjectClass();
        public abstract Property<String> getBindingClass();
        public abstract Property<String> getEngine();
        public abstract Property<String> getMethod();
        public abstract Property<String> getSolver();
        public abstract Property<Integer> getTimeoutMillis();
        public abstract Property<Integer> getMaxStates();
        public abstract Property<Long> getMaxWork();
        public abstract MapProperty<String, String> getRestrictions();
        public abstract Property<Boolean> getBounded();
        public abstract RegularFileProperty getReplayFile();
    }

    public abstract static class Contract {
        private final String name;

        @Inject
        public Contract(String name) {
            this.name = name;
        }

        public String getName() { return name; }
        public abstract RegularFileProperty getLaws();
        public abstract RegularFileProperty getProof();
        public abstract Property<String> getMachine();
        public abstract Property<String> getPackageName();
    }
}
