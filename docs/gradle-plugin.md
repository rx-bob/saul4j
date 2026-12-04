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
