plugins {
    `java-gradle-plugin`
}

group = rootProject.group
version = rootProject.version

repositories {
    mavenCentral()
}

dependencies {
    implementation(project(":"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.13.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.13.4")
}

gradlePlugin {
    plugins {
        create("saul") {
            id = "dev.saul4j"
            implementationClass = "dev.saul4j.gradle.SaulPlugin"
        }
    }
}

tasks.compileJava {
    options.release.set(17)
}

tasks.test {
    useJUnitPlatform()
}

tasks.processTestResources {
    from(rootProject.file("src/test/resources/contracts")) {
        include("Account.laws.saul", "Account.proof.saul")
        into("contracts")
    }
}

tasks.processTestResources {
    from(rootProject.file("examples/quota")) {
        include("build.gradle", "contracts/**", "src/**")
        into("quota-consumer")
    }
}
