# Saul Gradle plugin

The `dev.saul4j` plugin generates Java 11 source for the consumer's test source set. Run `./gradlew test` to generate adapters, compile test sources, and run tests. You can also run `./gradlew generateSaulAdapters` directly. The plugin supplies the packaged Saul runtime to the test classpath. Configuring JUnit remains part of the consumer build.

To use the plugin from a checkout, add the saul4j build to plugin management in the consumer's `settings.gradle`.

```groovy
pluginManagement {
    includeBuild('../saul4j')
}
```

Apply the plugin in `build.gradle`.

```groovy
plugins {
    id 'dev.saul4j'
}
```

By default, the plugin discovers `*.laws.saul` recursively under `src/test/resources`. It matches a proof by exact basename in the same directory. For example, `contracts/Account.laws.saul` selects machine `Account` and uses `contracts/Account.proof.saul` when present. The default generated package is `dev.saul4j.generated`. Generation owns `build/generated/saul/test` in each project.

Set properties in the `saul` extension to change the resource root or package, or declare an explicit adapter.

```groovy
saul {
    resourceRoot.set(layout.projectDirectory.dir('src/test/saul'))
    packageName.set('example.adapters')
    numericMode.set('compact')
    contracts {
        create('account') {
            laws.set(layout.projectDirectory.file('src/test/saul/service.saul'))
            proof.set(layout.projectDirectory.file('src/test/saul/implementation.saul'))
            machine.set('Account')
        }
        create('audit') {
            laws.set(layout.projectDirectory.file('src/test/saul/service.saul'))
            proof.set(layout.projectDirectory.file('src/test/saul/implementation.saul'))
            machine.set('Audit')
            packageName.set('example.audit')
        }
    }
}
```

Explicit declarations default the machine to their declaration name and inherit the extension package. Omit `proof` for a standalone source. An explicitly declared laws file replaces its conventional entry. Multiple explicit declarations can use the same laws file. Choose distinct generated packages if two declarations produce the same adapter name.

Test resources use Gradle's normal resource processing. When you select a custom resource root, `processTestResources` also copies resources relative to that directory. Contracts within that root get a generated descriptor for their root-relative resource names, so a typed fixture can call `SaulVerifier.verify(this)` without specifying contract locations. For explicit inputs outside the resource root, provide contract locations yourself and package the files through Gradle resources.

The default numeric mode is `big-integer`. Select `compact` to use narrower Java types for eligible bounded integers. Each project owns its generated source directory. Use `--build-cache` to reuse generation outputs for identical inputs after moving a checkout.

When applied, Checkstyle, SpotBugs 6, and JaCoCo report tasks exclude generated sources or classes by default. Handwritten classes in the generated package stay in the analysis inputs. Set `saul.excludeGeneratedFromAnalysis.set(false)` to include generated code in those tasks. For JaCoCo, this setting affects report inputs.

## Verify a compiled Java implementation

Run the quota consumer from the saul4j checkout. It uses the Gradle wrapper, Java 22 or later for building the packaged library, Zig as configured for the adjacent libsaul checkout, and Z3 5.4.1 for symbolic checks. Install that Z3 version separately and check it with `z3 -version`. Set `-Psolver=/absolute/path/to/z3` in the example to select another executable of that version.

```sh
./gradlew -p examples/quota saulVerify
./gradlew -p examples/quota saulVerify -Pengine=finite
```

The example binds `example.Quota` to the verified `Quota` machine under its custom `contracts` resource root. Both engines use the constructor marked `@SaulInit`, the `take` method and the same projection of `remaining` and `declined`. The finite domain has three initial values. A rejection at zero sets `declined` in both implementations. The full report is `examples/quota/build/reports/saul/verification/report.json`.

A verification declaration refers to a generated contract declaration or its discovered basename. Set `bindingClass` when a separate class supplies `@SaulContract` rejection metadata. The compiled subject and binding can live in the consumer's main or test output. The example uses test output, where the plugin supplies the runtime.

```groovy
saul.verifications {
    create('quota') {
        contract.set('Quota')
        subjectClass.set('example.Quota')
        engine.set('both')
        maxStates.set(10000)
        maxWork.set(100000L)
        timeoutMillis.set(10000)
    }
}
```

Choose `finite`, `symbolic` or `both`. Use `method.set('take')` to request a symbolic method obligation. Finite exploration checks an entire sequence from initialization. To request a bounded finite run, set `restrictions.put('init.initial', '0..1')` and `bounded.set(true)`. An action parameter uses the key `actionName.parameterName`. A boolean restriction takes `'true'` or `'false'`. Restrictions apply to the finite verdict. Symbolic obligations record their own representable input domains.

| Result | Scope of the evidence |
| --- | --- |
| Reachable counterexample | An initialization and ordered action inputs reproduce a divergence on a fresh instance. Finite exploration gives a shortest failing sequence. |
| Assumed-state counterexample | A solver assignment supplies all primitive fields and inputs. Replay restores a fresh fixture and compares Java with the native transition. Reachability is an independent question. |
| Bounded closure | Every reachable edge within the requested subranges matched. The report lists each range. |
| Conditional method proof | Every admitted input from a represented invariant state satisfies this method's outcome and successor obligations. |
| Class-wide sequence result | Finite closure covers all legal roots and actions, or symbolic induction discharges the constructor and all action obligations for a closed mutation surface. |
| Incomplete or unverified | Pending finite work, a vacuous domain, unsupported code, solver failure or timeout prevents the requested proof. Inspect the individual status and diagnostics. |

Finite exploration requires deterministic, sequential execution over a final service class with primitive instance state. The profile includes inherited and private fields, inspects helper calls, and diagnoses loops, recursion, external effects, synchronization and additional mutation paths. Java integer inputs range over the intersection of their signed primitive width and the declared Saul type. For example, a Java `long` representing `Nat` starts at zero. Java arithmetic still wraps at its JVM width inside a transition. The model uses mathematical arithmetic, including saturating natural subtraction. Symbolic checks support an acyclic instruction subset and return an unsupported verdict for operations outside their translation.

The report retains both results in `both` mode, including when a solver is unavailable. Each counterexample has an evidence file and a replay result when it can be reconstructed. A changed class, model or domain prevents confirmation. A mismatch between symbolic predictions and concrete outcomes is reported as an inconsistency. To replay a saved file with the quota consumer, set `-PsaulReplay=/absolute/path/to/evidence.json`. Its Gradle declaration passes that file to `replayFile`.

The consumer tests change initialization, the final allowed decrement and the rejected successor independently. Another variant rejects when `declined && remaining > 0`. That state cannot follow construction and calls to the correct controller, so the finite frontier closes. It satisfies the model's field bounds, so a symbolic method obligation produces an assumed-state counterexample.
