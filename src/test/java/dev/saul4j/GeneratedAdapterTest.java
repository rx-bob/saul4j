package dev.saul4j;

import dev.saul4j.codegen.ContractGenerator;
import dev.saul4j.generated.RouterAdapter;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class GeneratedAdapterTest {
    private static final String LAWS = "contracts/Router.laws.saul";
    private static final String PROOF = "contracts/Router.proof.saul";
    private static final String PACKAGE = "dev.saul4j.generated";

    @Test
    void readsBothStoresFromOneSnapshotAndDetectsIndexOnlyFault() {
        Router correct = new Router(false);
        SaulVerifier.verify(correct);
        assertTrue(correct.snapshots > 0);
        correct.assertSnapshotCounts();

        Router inconsistent = new Router(true);
        SaulViolation error = SaulVerifier.assertViolation(inconsistent, identity ->
                identity.getAction().equals("route") && identity.getFieldPath().get(0).equals("reverse_index"));
        assertEquals("field_mismatch", error.getKind());
        assertEquals("reverse_index", error.getFieldPath().get(0));
        inconsistent.assertSnapshotCounts();
    }

    @Test
    void generatedSourceIsDeterministicAndStaleAdaptersFailAtJava11(@TempDir Path temp) throws Exception {
        Path laws = contract(LAWS);
        Path proof = contract(PROOF);
        Path generated = ContractGenerator.generate(laws, proof, "Router", PACKAGE, temp.resolve("original"));
        Path repeated = ContractGenerator.generate(laws, proof, "Router", PACKAGE, temp.resolve("repeated"));
        assertArrayEquals(Files.readAllBytes(generated), Files.readAllBytes(repeated));

        Path implementation = temp.resolve("HandBuilt.java");
        Files.writeString(implementation, String.join("\n",
                "import dev.saul4j.SaulReplayScope;",
                "import dev.saul4j.SaulTransition;",
                "import dev.saul4j.generated.RouterAdapter;",
                "import java.math.BigInteger;",
                "public final class HandBuilt implements RouterAdapter<String> {",
                "  public SaulTransition<String> initialize(InitArgs args, SaulReplayScope scope) {",
                "    return SaulTransition.accepted(args.primaryAccount().add(args.indexAccount()).toString());",
                "  }",
                "  public SaulTransition<String> route(String subject, RouteArgs args) {",
                "    return SaulTransition.accepted(subject);",
                "  }",
                "  public Observation observe(String subject) {",
                "    return new Observation() {",
                "      public OptionRoute primary() { return OptionRoute.None.builder().build(); }",
                "      public OptionRoute reverseIndex() { return OptionRoute.None.builder().build(); }",
                "    };",
                "  }",
                "}"));
        Compilation valid = compile(generated, implementation, temp.resolve("valid"));
        assertEquals(0, valid.status, valid.output);

        String lawsSource = Files.readString(laws);
        String proofSource = Files.readString(proof);
        Path changedLaws = temp.resolve("Changed.laws.saul");
        Path changedProof = temp.resolve("Changed.proof.saul");
        Files.writeString(changedLaws, lawsSource.replace("action route(", "action route_request("));
        Files.writeString(changedProof, proofSource.replace("on route(", "on route_request("));
        Path renamed = ContractGenerator.generate(changedLaws, changedProof, "Router", PACKAGE, temp.resolve("renamed"));
        Compilation action = compile(renamed, implementation, temp.resolve("stale-action"));
        assertNotEquals(0, action.status);
        assertTrue(action.output.contains("routeRequest"), action.output);

        Files.writeString(changedLaws, lawsSource.replace("  init(", "  field epoch: Nat\n  init("));
        Files.writeString(changedProof, proofSource.replace("reverse_index: reverse_index)",
                "reverse_index: reverse_index, epoch: 0)"));
        Path expanded = ContractGenerator.generate(changedLaws, changedProof, "Router", PACKAGE, temp.resolve("expanded"));
        Compilation observation = compile(expanded, implementation, temp.resolve("stale-observation"));
        assertNotEquals(0, observation.status);
        assertTrue(observation.output.contains("epoch"), observation.output);
    }

    @Test
    void worldFieldRenameBreaksStaleJava11Source(@TempDir Path temp) throws Exception {
        Path laws = contract("contracts/ProviderQuotaRouter.laws.saul");
        Path proof = contract("contracts/ProviderQuotaRouter.proof.saul");
        String machine = "ProviderQuotaRouter";
        Path generated = ContractGenerator.generate(laws, proof, machine, PACKAGE, temp.resolve("original"));
        Path use = temp.resolve("WorldReader.java");
        Files.writeString(use, String.join("\n", "import dev.saul4j.SaulReplayScope;",
                "import dev.saul4j.generated.ProviderQuotaRouterAdapter;", "public class WorldReader {",
                "  public boolean owned(SaulReplayScope scope) {",
                "    return ProviderQuotaRouterAdapter.context(scope).world().firstOwned();", "  }", "}"));
        Compilation valid = compile(generated, use, temp.resolve("valid"));
        assertEquals(0, valid.status, valid.output);

        Path changedLaws = temp.resolve(laws.getFileName());
        Path changedProof = temp.resolve(proof.getFileName());
        Files.writeString(changedLaws, Files.readString(laws).replace("first_owned", "first_active"));
        Files.writeString(changedProof, Files.readString(proof).replace("first_owned", "first_active"));
        Path renamed = ContractGenerator.generate(changedLaws, changedProof, machine, PACKAGE, temp.resolve("renamed"));
        Compilation stale = compile(renamed, use, temp.resolve("stale-world"));
        assertNotEquals(0, stale.status);
        assertTrue(stale.output.contains("firstOwned"), stale.output);
    }

    @Test
    void addingEffectParameterBreaksStaleJava11Source(@TempDir Path temp) throws Exception {
        Path laws = contract("contracts/ProviderQuotaRouter.laws.saul");
        Path proof = contract("contracts/ProviderQuotaRouter.proof.saul");
        String machine = "ProviderQuotaRouter";
        Path generated = ContractGenerator.generate(laws, proof, machine, PACKAGE, temp.resolve("original"));
        Path use = temp.resolve("ProviderStub.java");
        Files.writeString(use, String.join("\n", "import dev.saul4j.generated.ProviderQuotaRouterAdapter.*;",
                "public class ProviderStub {",
                "  public ResultNatSymbol query(Context context, Account account, Topic topic) {",
                "    return context.effects().providerQuery(account, topic);", "  }", "}"));
        Compilation valid = compile(generated, use, temp.resolve("valid"));
        assertEquals(0, valid.status, valid.output);

        Path changedLaws = temp.resolve(laws.getFileName());
        Path changedProof = temp.resolve(proof.getFileName());
        Files.writeString(changedLaws, Files.readString(laws).replace(
                "effect provider_query(account: Account, topic: Topic)",
                "effect provider_query(account: Account, topic: Topic, units: Nat)"));
        Files.writeString(changedProof, Files.readString(proof)
                .replace("def provider_query(self, account: Account, topic: Topic)",
                        "def provider_query(self, account: Account, topic: Topic, units: Nat)")
                .replaceAll("provider_query\\(([^()]+), topic\\)", "provider_query($1, topic, 1)"));
        Path updated = ContractGenerator.generate(changedLaws, changedProof, machine, PACKAGE, temp.resolve("updated"));
        Compilation stale = compile(updated, use, temp.resolve("stale-effect"));
        assertNotEquals(0, stale.status);
        assertTrue(stale.output.contains("providerQuery"), stale.output);
    }

    @Test
    void compilesGeneratedRecursiveGenericValuesAtJava11(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("TreeStore.laws.saul");
        Path proof = temp.resolve("TreeStore.proof.saul");
        Files.writeString(laws, String.join("\n", "type Tree(T)", "  leaf(value: T)",
                "  branch(left: Tree(T), right: Tree(T))", "end", "record Envelope(T)", "  field tree: Tree(T)",
                "end", "machine TreeStore", "  field root: Tree(Nat)", "  init(seed: Envelope(Nat))",
                "  action replace(value: Tree(Nat))", "end", ""));
        Files.writeString(proof, String.join("\n", "require \"LAWS\"", "implement TreeStore",
                "  def init(seed: Envelope(Nat)) : StepResult(TreeStore)",
                "    StepResult.accepted(TreeStore.new(root: seed.tree))", "  end",
                "  on replace(value: Tree(Nat)) do", "    self.with(root: value)", "  end", "end", ""));
        Path adapter = ContractGenerator.generate(laws, proof, "TreeStore", PACKAGE, temp.resolve("generated"));
        Path use = temp.resolve("ConstructTree.java");
        Files.writeString(use, String.join("\n", "import java.math.BigInteger;",
                "import dev.saul4j.generated.TreeStoreAdapter.*;", "public class ConstructTree {",
                "  public InitArgs args() {",
                "    TreeNat leaf = TreeNat.Leaf.builder().value(BigInteger.ONE).build();",
                "    TreeNat tree = TreeNat.Branch.builder().left(leaf).right(leaf).build();",
                "    return InitArgs.builder().seed(EnvelopeNat.builder().tree(tree).build()).build();",
                "  }", "}"));
        Compilation compiled = compile(adapter, use, temp.resolve("compiled"));
        assertEquals(0, compiled.status, compiled.output);
    }

    @Test
    void rejectsCollidingJavaNamesWithTheSourceContext(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("Collision.laws.saul");
        Path proof = temp.resolve("Collision.proof.saul");
        Files.writeString(laws, String.join("\n", "machine Collision", "  init()", "  action read_index()",
                "  action readIndex()", "end", ""));
        Files.writeString(proof, String.join("\n", "require \"LAWS\"", "implement Collision",
                "  def init() : StepResult(Collision)", "    StepResult.accepted(Collision.new())", "  end",
                "  on read_index() do", "    self", "  end", "  on readIndex() do", "    self", "  end", "end", ""));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ContractGenerator.generate(laws, proof, "Collision", PACKAGE, temp.resolve("output")));
        assertTrue(error.getMessage().contains(laws.toString()), error.getMessage());
        assertTrue(error.getMessage().contains("both generate readIndex"), error.getMessage());
    }

    @Test
    void rejectsVariantCollidingWithItsEnclosingAdapter(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("Foo.laws.saul");
        Path proof = temp.resolve("Foo.proof.saul");
        Files.writeString(laws, String.join("\n", "type Item", "  foo_adapter(value: Nat)", "end", "machine Foo",
                "  field item: Item", "  init()", "  action noop()", "end", ""));
        Files.writeString(proof, String.join("\n", "require \"LAWS\"", "implement Foo",
                "  def init() : StepResult(Foo)", "    StepResult.accepted(Foo.new(item: Item.foo_adapter(1)))",
                "  end", "  on noop() do", "    self", "  end", "end", ""));
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ContractGenerator.generate(laws, proof, "Foo", PACKAGE, temp.resolve("output")));
        assertTrue(error.getMessage().contains(laws.toString()), error.getMessage());
        assertTrue(error.getMessage().contains("reserved generated type FooAdapter"), error.getMessage());
    }

    private static Path contract(String resource) throws Exception {
        return Path.of(GeneratedAdapterTest.class.getResource("/" + resource).toURI());
    }

    private static Compilation compile(Path adapter, Path implementation, Path output) throws Exception {
        Path runtime = Path.of(SaulTypedMachine.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ByteArrayOutputStream diagnostics = new ByteArrayOutputStream();
        int status = ToolProvider.getSystemJavaCompiler().run(null, diagnostics, diagnostics, "--release", "11",
                "-classpath", runtime.toString(), "-d", output.toString(), adapter.toString(), implementation.toString());
        return new Compilation(status, diagnostics.toString(StandardCharsets.UTF_8));
    }

    private static final class Compilation {
        final int status;
        final String output;

        Compilation(int status, String output) {
            this.status = status;
            this.output = output;
        }
    }

    @SaulContract(laws = LAWS, proof = PROOF, machine = "Router", traces = 12, maxSteps = 6, seed = 42)
    static final class Router implements RouterAdapter<Stores> {
        final boolean brokenIndex;
        int snapshots;
        int primaryReads;
        int indexReads;
        int openSnapshots;

        Router(boolean brokenIndex) {
            this.brokenIndex = brokenIndex;
        }

        @Override public SaulTransition<Stores> initialize(InitArgs args, SaulReplayScope scope) {
            return SaulTransition.accepted(new Stores(entry(Topic.FIRST, args.primaryAccount()),
                    entry(Topic.SECOND, args.indexAccount())));
        }

        @Override public SaulTransition<Stores> route(Stores stores, RouteArgs args) {
            synchronized (stores) {
                stores.primary = entry(args.topic(), args.account());
                if (!brokenIndex) stores.reverseIndex = entry(args.topic(), args.account());
            }
            return SaulTransition.accepted(stores);
        }

        @Override public Observation observe(Stores stores) {
            synchronized (stores) {
                try (Snapshot snapshot = new Snapshot(stores)) {
                    return State.builder().primary(snapshot.primary()).reverseIndex(snapshot.reverseIndex()).build();
                }
            }
        }

        void assertSnapshotCounts() {
            assertEquals(snapshots, primaryReads);
            assertEquals(snapshots, indexReads);
            assertEquals(0, openSnapshots);
        }

        private OptionRoute entry(Topic topic, BigInteger account) {
            return OptionRoute.Some.builder().value(Route.builder().topic(topic).account(account).build()).build();
        }

        final class Snapshot implements AutoCloseable {
            final Stores stores;

            Snapshot(Stores stores) {
                this.stores = stores;
                snapshots++;
                openSnapshots++;
            }

            OptionRoute primary() {
                assertEquals(1, openSnapshots);
                primaryReads++;
                return stores.primary;
            }

            OptionRoute reverseIndex() {
                assertEquals(1, openSnapshots);
                indexReads++;
                return stores.reverseIndex;
            }

            @Override public void close() {
                openSnapshots--;
            }
        }
    }

    static final class Stores {
        RouterAdapter.OptionRoute primary;
        RouterAdapter.OptionRoute reverseIndex;

        Stores(RouterAdapter.OptionRoute primary, RouterAdapter.OptionRoute reverseIndex) {
            this.primary = primary;
            this.reverseIndex = reverseIndex;
        }
    }
}
