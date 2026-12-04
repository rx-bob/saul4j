package dev.saul4j.gradle;

import javax.inject.Inject;
import org.gradle.api.Action;
import org.gradle.api.NamedDomainObjectContainer;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.provider.Property;

public abstract class SaulExtension {
    private final NamedDomainObjectContainer<Contract> contracts;

    @Inject
    public SaulExtension(ObjectFactory objects) {
        contracts = objects.domainObjectContainer(Contract.class, name -> {
            Contract contract = objects.newInstance(Contract.class, name);
            contract.getMachine().convention(name);
            return contract;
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
