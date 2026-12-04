package dev.saul4j;

import dev.saul4j.codegen.ContractGenerator;
import dev.saul4j.generated.RouterAdapter;
import dev.saul4j.internal.JsonCodec;
import dev.saul4j.internal.NativeBackend;
import dev.saul4j.internal.NativeLoader;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.InvocationTargetException;
import java.math.BigInteger;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    void resourceDefaultsAndAnnotationBudgetsCanBeOverriddenForOneRun() {
        MixedRouter fixture = new MixedRouter();
        assertEquals("contracts/Router.laws.saul", fixture.contractDescriptor().getLaws());
        assertEquals(0, SaulVerifier.verifyWithCoverage(fixture).getSnapshots());
        assertTrue(SaulVerifier.forMachine(fixture).seed(17).traces(15).maxSteps(6)
                .verifyWithCoverage().getSnapshots() > 0);
        assertEquals(0, SaulVerifier.verifyWithCoverage(fixture).getSnapshots());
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
    void resourceDescriptorsAreRelocatableAndLawNamesCheckedByJavac(@TempDir Path temp) throws Exception {
        Path laws = contract("contracts/ProviderQuotaRouter.laws.saul");
        Path proof = contract("contracts/ProviderQuotaRouter.proof.saul");
        Path use = temp.resolve("LawReader.java");
        Files.writeString(use, "import dev.saul4j.generated.ProviderQuotaRouterAdapter; "
                + "class LawReader { String name = ProviderQuotaRouterAdapter.Laws.REROUTES_AFTER_EXPIRY; }");
        byte[] previous = null;
        for (String location : new String[]{"one", "two"}) {
            Path root = Files.createDirectories(temp.resolve(location));
            Path resources = Files.createDirectories(root.resolve("contracts"));
            Path localLaws = Files.copy(laws, resources.resolve(laws.getFileName()));
            Path localProof = Files.copy(proof, resources.resolve(proof.getFileName()));
            Path generated = ContractGenerator.generate(localLaws, localProof, "ProviderQuotaRouter", PACKAGE,
                    root.resolve("sources"), root);
            byte[] current = Files.readAllBytes(generated);
            if (previous != null) assertArrayEquals(previous, current);
            previous = current;
            assertEquals(0, compile(generated, use, root.resolve("valid")).status);
            assertThrows(IllegalArgumentException.class, () -> ContractGenerator.generate(localLaws, localProof,
                    "ProviderQuotaRouter", PACKAGE, root.resolve("sources"), root.resolve("sources")));
            Files.writeString(localLaws, Files.readString(localLaws).replace("reroutes_after_expiry", "after_expiry"));
            Files.writeString(localProof, Files.readString(localProof).replace("reroutes_after_expiry", "after_expiry"));
            Path renamed = ContractGenerator.generate(localLaws, localProof, "ProviderQuotaRouter", PACKAGE,
                    root.resolve("sources"), root);
            assertNotEquals(0, compile(renamed, use, root.resolve("stale")).status);
        }
    }

    @Test
    void descriptionNamesExactlyTheTargetsFromTheCoverageReport() throws Exception {
        Path laws = contract("contracts/ProviderQuotaRouter.laws.saul");
        Path proof = contract("contracts/ProviderQuotaRouter.proof.saul");
        byte[] machine = "ProviderQuotaRouter".getBytes(StandardCharsets.UTF_8);
        NativeBackend nativeBackend = NativeLoader.load();
        long bundle = nativeBackend.bundleCompile(laws.toString().getBytes(StandardCharsets.UTF_8),
                Files.readAllBytes(laws), proof.toString().getBytes(StandardCharsets.UTF_8), Files.readAllBytes(proof));
        assertNotEquals(0, bundle);
        try {
            Map<?, ?> description = (Map<?, ?>) JsonCodec.parse(nativeBackend.machineDescribe(bundle, machine));
            long coverage = nativeBackend.coverageStart(bundle, machine);
            assertNotEquals(0, coverage);
            try {
                Map<?, ?> report = (Map<?, ?>) JsonCodec.parse(nativeBackend.coverageReportRequired(coverage, "[]".getBytes(StandardCharsets.UTF_8)));
                List<String> names = new ArrayList<>();
                for (Object target : (List<?>) report.get("targets")) {
                    names.add((String) ((Map<?, ?>) target).get("name"));
                }
                assertTrue(names.contains("reroutes_after_expiry"));
                assertEquals(names, description.get("coverage_targets"));
            } finally {
                nativeBackend.coverageFree(coverage);
            }
        } finally {
            nativeBackend.bundleFree(bundle);
        }
    }

    @Test
    void standaloneDescriptorLoadsOnlyItsPackagedLaws(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("Standalone.saul");
        Files.writeString(laws, """
                machine Standalone
                  field count: Nat
                  init()
                  action increment()
                end

                implement Standalone
                  def init() : StepResult(Standalone)
                    StepResult.accepted(Standalone.new(count: 0))
                  end
                  on increment() do
                    self.with(count: self.count + 1)
                  end
                end
                """);
        Path source = ContractGenerator.generate(laws, null, "Standalone", PACKAGE, temp.resolve("src"), temp);
        Path use = temp.resolve("PackagedStandalone.java");
        Files.writeString(use, """
                import dev.saul4j.generated.StandaloneAdapter;
                import dev.saul4j.*;
                import java.math.BigInteger;
                public class PackagedStandalone implements StandaloneAdapter<BigInteger> {
                    public SaulTransition<BigInteger> initialize(InitArgs args, SaulReplayScope scope) {
                        return SaulTransition.accepted(BigInteger.ZERO);
                    }
                    public SaulTransition<BigInteger> increment(BigInteger subject) {
                        return SaulTransition.accepted(subject.add(BigInteger.ONE));
                    }
                    public Observation observe(BigInteger subject) { return () -> subject; }
                }
                """);
        Path classes = temp.resolve("classes");
        Compilation compilation = compile(source, use, classes);
        assertEquals(0, compilation.status, compilation.output);
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[]{classes.toUri().toURL()}, getClass().getClassLoader())) {
            SaulTypedMachine<?> fixture = (SaulTypedMachine<?>) loader.loadClass("PackagedStandalone")
                    .getDeclaredConstructor().newInstance();
            assertEquals("Standalone.saul", fixture.contractDescriptor().getLaws());
            assertNull(fixture.contractDescriptor().getProof());
            SaulVerificationException missing = assertThrows(SaulVerificationException.class,
                    () -> SaulVerifier.verify(fixture));
            assertTrue(missing.getMessage().contains("Standalone.saul"));
            Files.copy(laws, classes.resolve(laws.getFileName()));
            SaulVerifier.verify(fixture);
        }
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
    void preludeHelpersPreserveVariantsAndPortableValuesAtJava11(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("Values.saul");
        Files.writeString(laws, """
                type OwnOption
                  none
                  some(value: Nat)
                  unavailable
                end
                machine Values
                  field nested: Option(Option(Nat))
                  field reply: Result(Nat, Symbol)
                  field own: OwnOption
                  init()
                  action replace(nested: Option(Option(Nat)), reply: Result(Nat, Symbol), own: OwnOption)
                end
                implement Values
                  def init() : StepResult(Values)
                    StepResult.accepted(Values.new(nested: Option.some(Option.none), reply: Result.ok(0), own: OwnOption.unavailable))
                  end
                  on replace(nested: Option(Option(Nat)), reply: Result(Nat, Symbol), own: OwnOption) do
                    self.with(nested: nested, reply: reply, own: own)
                  end
                end
                """);
        Path adapter = ContractGenerator.generate(laws, null, "Values", PACKAGE, temp.resolve("generated"));
        Path use = temp.resolve("UseValues.java");
        Files.writeString(use, """
                import dev.saul4j.generated.ValuesAdapter;
                import dev.saul4j.SaulReplayScope;
                import dev.saul4j.SaulTransition;
                import java.math.BigInteger;
                import java.util.List;
                import java.util.Map;
                import java.util.Optional;
                public class UseValues implements ValuesAdapter<ValuesAdapter.State> {
                    public SaulTransition<State> initialize(InitArgs args, SaulReplayScope scope) {
                        return SaulTransition.accepted(State.builder().nested(OptionOptionNat.some(OptionNat.none()))
                            .reply(ResultNatSymbol.ok(BigInteger.ZERO)).own(OwnOption.None.builder().build()).build());
                    }
                    public SaulTransition<State> replace(State state, ReplaceArgs args) {
                        return SaulTransition.accepted(State.builder().nested(args.nested()).reply(args.reply())
                            .own(args.own()).build());
                    }
                    public Observation observe(State state) { return state; }
                    public static void verify() throws Throwable {
                        UseValues adapter = new UseValues();
                        OptionNat nested = OptionNat.fromOptional(Optional.empty());
                        if (!nested.equals(OptionNat.None.builder().build())) throw new AssertionError();
                        if (!OptionNat.fromOptional(Optional.of(BigInteger.ONE)).toOptional()
                                .equals(Optional.of(BigInteger.ONE))) throw new AssertionError();
                        if (!OptionNat.ofNullable(null).toOptional().isEmpty()) throw new AssertionError();
                        if (OptionOptionNat.some(nested).equals(OptionOptionNat.none())) throw new AssertionError();
                        if (!OptionOptionNat.some(nested).toOptional().isPresent()) throw new AssertionError();
                        ResultNatSymbol ok = ResultNatSymbol.ok(BigInteger.ZERO);
                        ResultNatSymbol err = ResultNatSymbol.err("invalid");
                        if (!ok.isOk() || ok.isErr() || !ok.okValue().equals(BigInteger.ZERO)) throw new AssertionError();
                        if (!err.isErr() || err.isOk() || !err.errValue().equals("invalid")) throw new AssertionError();
                        try { ok.errValue(); throw new AssertionError(); }
                        catch (IllegalStateException expected) {
                            if (!expected.getMessage().contains(".err")) throw new AssertionError(expected);
                        }
                        try { err.okValue(); throw new AssertionError(); }
                        catch (IllegalStateException expected) {
                            if (!expected.getMessage().contains(".ok")) throw new AssertionError(expected);
                        }
                        for (ResultNatSymbol result : List.of(ok, err)) {
                            for (OptionOptionNat option : List.of(OptionOptionNat.none(), OptionOptionNat.some(nested))) {
                                State state = State.builder().nested(option).reply(result)
                                    .own(OwnOption.Some.builder().value(BigInteger.ONE).build()).build();
                                Map<String, Object> portable = adapter.snapshot(state);
                                State decoded = adapter.invokeAction(state, "replace",
                                    List.of(portable.get("nested"), portable.get("reply"), portable.get("own"))).getSubject();
                                if (!state.equals(decoded)) throw new AssertionError(portable);
                            }
                        }
                    }
                }
                """);
        Path classes = temp.resolve("classes");
        Compilation valid = compile(adapter, use, classes);
        assertEquals(0, valid.status, valid.output);
        try (java.net.URLClassLoader loader = new java.net.URLClassLoader(
                new java.net.URL[]{classes.toUri().toURL()}, getClass().getClassLoader())) {
            loader.loadClass("UseValues").getMethod("verify").invoke(null);
        }
        Files.writeString(use, """
                import dev.saul4j.generated.ValuesAdapter.OwnOption;
                public class UseValues { OwnOption value = OwnOption.none(); }
                """);
        Compilation ordinary = compile(adapter, use, temp.resolve("ordinary"));
        assertNotEquals(0, ordinary.status);
        assertTrue(ordinary.output.contains("none"), ordinary.output);
    }

    @Test
    void compactIntegerRangesCompileAtJava11AndDecodeNestedValuesExactly(@TempDir Path temp) throws Exception {
        Path laws = temp.resolve("Ranges.laws.saul");
        Path proof = temp.resolve("Ranges.proof.saul");
        Files.writeString(laws, """
                type Topic
                  t1
                  t2
                end
                machine Ranges
                  field exact_int: Int(-2147483648..2147483647)
                  field below_int: Int(-2147483649..0)
                  field above_int: Int(0..2147483648)
                  field exact_long: Int(-9223372036854775808..9223372036854775807)
                  field above_long: Nat(0..9223372036854775808)
                  field raw: Nat
                  world ttl: Map(Topic, Nat(0..7))
                  world fallback: Option(Nat(0..7))
                  effect query(limit: Nat(0..7)): Int(-9223372036854775808..9223372036854775807)
                  init()
                  action idle()
                end
                """);
        Files.writeString(proof, """
                require "LAWS"
                implement Ranges
                  def init() : StepResult(Ranges)
                    StepResult.accepted(Ranges.new(exact_int: 0, below_int: 0, above_int: 0, exact_long: 0, above_long: 0, raw: 0))
                  end
                  on idle() do
                    self
                  end
                end
                implement RangesWorld
                  def init() : StepResult(RangesWorld)
                    StepResult.accepted(RangesWorld.new(ttl: Map.new(t1: 0, t2: 7), fallback: Option.some(7)))
                  end
                  def query(self, limit: Nat(0..7)) : RangesWorld_query_Effect
                    RangesWorld_query_Effect.new(world: self, result: 0)
                  end
                end
                """);
        Path adapter = ContractGenerator.generate(laws, proof, "Ranges", PACKAGE,
                ContractGenerator.NumericMode.COMPACT, temp.resolve("generated"), temp);
        Path cli = temp.resolve("cli");
        ContractGenerator.main(new String[] { "--laws", laws.toString(), "--proof", proof.toString(),
                "--machine", "Ranges", "--package", PACKAGE, "--output", cli.toString(),
                "--resource-root", temp.toString(), "--numeric-mode", "compact" });
        assertArrayEquals(Files.readAllBytes(adapter), Files.readAllBytes(
                cli.resolve(PACKAGE.replace('.', '/')).resolve("RangesAdapter.java")));
        Path use = temp.resolve("ReadRanges.java");
        Files.writeString(use, """
                import dev.saul4j.generated.RangesAdapter.*;
                import java.math.BigInteger;
                import java.util.Map;
                import java.util.Optional;
                public class ReadRanges {
                    public Map<Topic, Integer> leases(World world) { return world.ttl(); }
                    public long query(Effects effects) { return effects.query(7); }
                    public static void verifyOptional() {
                        Optional<Integer> present = OptionNat0To7.fromOptional(Optional.of(7)).toOptional();
                        if (!present.equals(Optional.of(7))) throw new AssertionError(present);
                        if (!OptionNat0To7.ofNullable(null).toOptional().isEmpty()) throw new AssertionError();
                    }
                    public State endpoints() {
                        return State.builder().exactInt(Integer.MIN_VALUE)
                                .belowInt(-2147483649L).aboveInt(2147483648L).exactLong(Long.MAX_VALUE)
                                .aboveLong(new BigInteger("9223372036854775808")).raw(BigInteger.ZERO).build();
                    }
                }
                """);
        Path compiled = temp.resolve("compiled");
        Compilation result = compile(adapter, use, compiled);
        assertEquals(0, result.status, result.output);

        try (URLClassLoader loader = new URLClassLoader(new URL[] {compiled.toUri().toURL()}, getClass().getClassLoader());
             SaulReplayScope scope = new SaulReplayScope(field -> Map.of("t1", 8, "t2", 7), (name, args) -> {
                 assertEquals("query", name);
                 assertArrayEquals(new Object[] {BigInteger.valueOf(7)}, args);
                 return BigInteger.valueOf(Long.MIN_VALUE);
             })) {
            loader.loadClass("ReadRanges").getMethod("verifyOptional").invoke(null);
            Class<?> state = loader.loadClass(PACKAGE + ".RangesAdapter$State");
            assertEquals(int.class, state.getMethod("exactInt").getReturnType());
            for (String field : new String[] {"belowInt", "aboveInt", "exactLong"}) {
                assertEquals(long.class, state.getMethod(field).getReturnType());
            }
            for (String field : new String[] {"aboveLong", "raw"}) {
                assertEquals(BigInteger.class, state.getMethod(field).getReturnType());
            }

            Class<?> generated = loader.loadClass(PACKAGE + ".RangesAdapter");
            Object context = generated.getMethod("context", SaulReplayScope.class).invoke(null, scope);
            Object world = context.getClass().getMethod("world").invoke(context);
            InvocationTargetException invalid = assertThrows(InvocationTargetException.class,
                    () -> world.getClass().getMethod("ttl").invoke(world));
            assertInstanceOf(IllegalArgumentException.class, invalid.getCause());
            assertTrue(invalid.getCause().getMessage().contains("0..7"));
            Object effects = context.getClass().getMethod("effects").invoke(context);
            assertEquals(Long.MIN_VALUE, effects.getClass().getMethod("query", int.class).invoke(effects, 7));
        }
    }

    @Test
    void selectorSourceRejectsRenamedDeclarationsAndWrongKeyTypeAtJava11(@TempDir Path temp) throws Exception {
        Path laws = contract("contracts/ProviderQuotaRouter.laws.saul");
        Path proof = contract("contracts/ProviderQuotaRouter.proof.saul");
        String machine = "ProviderQuotaRouter";
        Path generated = ContractGenerator.generate(laws, proof, machine, PACKAGE, temp.resolve("original"));
        String source = String.join("\n", "import dev.saul4j.SaulViolation;",
                "import dev.saul4j.generated.ProviderQuotaRouterAdapter.*;",
                "public class SelectFailure {",
                "  public boolean matches(SaulViolation.Identity failure) {",
                "    return Selectors.Actions.onRoute().test(failure) && (Selectors.Effects.providerQuery().test(failure)",
                "         || Selectors.Fields.primary().at(Topic.T1).asSome().value().asSecond().expects(failure));",
                "  }", "}");
        Path use = temp.resolve("SelectFailure.java");
        Files.writeString(use, source);
        Compilation valid = compile(generated, use, temp.resolve("valid"));
        assertEquals(0, valid.status, valid.output);

        Files.writeString(use, source.replace("Topic.T1", "Account.FIRST"));
        Compilation invalid = compile(generated, use, temp.resolve("wrong-key"));
        assertNotEquals(0, invalid.status);
        assertTrue(invalid.output.contains("Account") && invalid.output.contains("Topic"), invalid.output);

        Path changedLaws = temp.resolve(laws.getFileName());
        Path changedProof = temp.resolve(proof.getFileName());
        Files.writeString(changedLaws, renameRouterDeclarations(Files.readString(laws)));
        Files.writeString(changedProof, renameRouterDeclarations(Files.readString(proof)));
        Path renamed = ContractGenerator.generate(changedLaws, changedProof, machine, PACKAGE, temp.resolve("renamed"));
        Files.writeString(use, source);
        Compilation stale = compile(renamed, use, temp.resolve("stale"));
        assertNotEquals(0, stale.status);
        for (String name : List.of("onRoute", "providerQuery", "primary", "T1")) {
            assertTrue(stale.output.contains(name), stale.output);
        }
    }

    private static String renameRouterDeclarations(String source) {
        return source.replaceAll("\\broute\\b", "choose_route").replaceAll("\\bprimary\\b", "main_store")
                .replaceAll("\\bt1\\b", "topic_one").replace("provider_query", "fetch_provider");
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
                "  public boolean matches(dev.saul4j.SaulViolation.Identity failure) {",
                "    return Selectors.Fields.root().asBranch().left().asBranch().right().asLeaf().value().test(failure);",
                "  }",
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

    @SaulContract(traces = 0, maxSteps = 0)
    static final class MixedRouter extends Router {
        MixedRouter() { super(false); }
    }

    static class Router implements RouterAdapter<Stores> {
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
