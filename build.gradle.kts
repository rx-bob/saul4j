plugins {
    java
}

group = "dev.saul4j"
version = "0.1.0"

repositories {
    mavenCentral()
}

val profileRuntime by configurations.creating
configurations.compileOnly { extendsFrom(profileRuntime) }

dependencies {
    profileRuntime("org.ow2.asm:asm-tree:9.9")
    compileOnly("org.junit.jupiter:junit-jupiter-api:5.13.4")
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
}

val java22 = sourceSets.create("java22") {
    compileClasspath += sourceSets.main.get().output
}
tasks.named<JavaCompile>("compileJava") {
    options.release.set(11)
}
tasks.named<JavaCompile>(java22.compileJavaTaskName) {
    options.release.set(22)
}
tasks.named<JavaCompile>("compileTestJava") {
    options.release.set(21)
}

val libsaul = file(providers.gradleProperty("libsaulDir").getOrElse("../libsaul"))
tasks.processTestResources {
    from(libsaul.resolve("tests/fixtures")) {
        include("ProviderQuotaRouter.laws.saul", "ProviderQuotaRouter.proof.saul", "router_observations.json",
            "FiniteTopicRouter.laws.saul", "FiniteTopicRouter.proof.saul",
            "BoundedQuota.laws.saul", "BoundedQuota.proof.saul")
        into("contracts")
    }
}
val nativeDir = layout.buildDirectory.dir("native")
val nativeJniName = System.mapLibraryName("saul4j_jni")
val nativeSaulName = System.mapLibraryName("saul")
val jdkHome = file(System.getProperty("java.home"))
val platform = if (System.getProperty("os.name").startsWith("Mac")) "darwin" else "linux"
val buildZig by tasks.registering(Exec::class) {
    workingDir(libsaul)
    commandLine("zig", "build", "-Doptimize=ReleaseFast")
}
val buildNative by tasks.registering(Exec::class) {
    dependsOn(buildZig)
    val jniSource = file("native/saul4j_jni.c")
    inputs.files(jniSource, libsaul.resolve("zig-out/lib/libsaul.a"),
        libsaul.resolve("zig-out/lib/$nativeSaulName"), libsaul.resolve("zig-out/include/libsaul.h"))
    outputs.files(nativeDir.map { it.file(nativeJniName) }, nativeDir.map { it.file(nativeSaulName) })
    val target = nativeDir.get().asFile
    commandLine("zig", "cc", "-shared", "-O2",
        "-I${jdkHome.resolve("include")}", "-I${jdkHome.resolve("include/$platform")}",
        "-I${libsaul.resolve("zig-out/include")}", jniSource, libsaul.resolve("zig-out/lib/libsaul.a"),
        "-o", target.resolve(nativeJniName))
    doFirst { target.mkdirs() }
    doLast { libsaul.resolve("zig-out/lib/$nativeSaulName").copyTo(target.resolve(nativeSaulName), overwrite = true) }
}

tasks.jar {
    dependsOn(buildNative)
    into("META-INF/versions/22") { from(java22.output) }
    into("native") { from(nativeDir) }
    from({ profileRuntime.map { zipTree(it) } }) {
        include("org/objectweb/asm/**")
    }
    manifest.attributes["Multi-Release"] = "true"
}

fun generateTestAdapter(
    machine: String,
    contracts: File = file("src/test/resources/contracts"),
    packageName: String = "dev.saul4j.generated",
    compact: Boolean = false,
) = tasks.register<JavaExec>("generate${machine}${if (compact) "Compact" else ""}Adapter") {
    val laws = contracts.resolve("$machine.laws.saul")
    val proof = contracts.resolve("$machine.proof.saul")
    val output = layout.buildDirectory.dir("generated/saul/test/${if (compact) "$machine-compact" else machine}")
    inputs.files(laws, proof).withPathSensitivity(PathSensitivity.RELATIVE)
    outputs.dir(output)
    classpath = files(tasks.jar)
    mainClass.set("dev.saul4j.codegen.ContractGenerator")
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    args("--laws", laws.absolutePath, "--proof", proof.absolutePath, "--machine", machine,
        "--package", packageName, "--output", output.get().asFile.absolutePath)
    if (machine == "Router" || machine == "Account") args("--resource-root", contracts.parentFile.absolutePath)
    if (compact) args("--numeric-mode", "compact")
    doFirst { delete(output) }
}

for (machine in listOf("Account", "Router")) {
    sourceSets.test.get().java.srcDir(generateTestAdapter(machine))
}

for (machine in listOf("FiniteTopicRouter", "BoundedQuota", "ProviderQuotaRouter")) {
    sourceSets.test.get().java.srcDir(generateTestAdapter(machine, libsaul.resolve("tests/fixtures")))
}

sourceSets.test.get().java.srcDir(generateTestAdapter(
    "BoundedQuota", libsaul.resolve("tests/fixtures"), "dev.saul4j.generated.compact", compact = true,
))

fun Test.withPackagedNativeLibrary() {
    dependsOn(tasks.jar)
    useJUnitPlatform()
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = files(tasks.jar) + (sourceSets.test.get().runtimeClasspath - sourceSets.main.get().output)
}

tasks.test {
    withPackagedNativeLibrary()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

val jdk21Home = providers.gradleProperty("jdk21Home")
    .orElse(providers.environmentVariable("JDK21_HOME"))
    .orElse(file("${System.getProperty("user.home")}/Library/Java/JavaVirtualMachines/temurin-21.0.12.1/Contents/Home").path)
val testJdk21 by tasks.registering(Test::class) {
    withPackagedNativeLibrary()
    val installed = file(jdk21Home.get()).resolve("bin/java")
    if (installed.isFile) {
        executable = installed.path
    } else {
        javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) })
    }
    shouldRunAfter(tasks.test)
}
tasks.check {
    dependsOn(testJdk21)
}

tasks.check {
    dependsOn(":gradle-plugin:check")
}
