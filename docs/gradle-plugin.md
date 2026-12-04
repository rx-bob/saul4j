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

Test resources use Gradle's normal resource processing. The configured resource root is added to the test resource source set, so a resource's classpath name is relative to that root.
