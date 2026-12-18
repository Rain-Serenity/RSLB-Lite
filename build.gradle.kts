plugins {
    id("java-library")
    id("com.gradleup.shadow") version "9.6.1"
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"
    id("xyz.jpenilla.run-paper") version "3.1.0"
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    paperweight.paperDevBundle("26.4.1.build.+")

    compileOnly("org.jetbrains:annotations:26.1.0")
    compileOnly("org.projectlombok:lombok:1.18.48")
    annotationProcessor("org.projectlombok:lombok:1.18.48")

    // Paper 26.4 起改用 GeyserMC 维护的 configurate 分支（包名仍为 org.spongepowered.configurate），
    // 与 dev bundle 中声明的 4.3.0 对齐，避免 capability 冲突（org.spongepowered:configurate-core）。
    implementation("org.geysermc.configurate:configurate-yaml:4.3.0")
    implementation("org.geysermc.configurate:configurate-core:4.3.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.0")
    implementation("com.squareup.okio:okio-jvm:3.18.2")
    implementation("com.google.code.gson:gson:2.14.0")
    // okhttp 5.x 依赖 kotlin-stdlib。Shadow 9.6.1 读取 2.2.21 的 PlatformImplementationsKt 时
    // 会得到空字节流并抛 ClassReader 越界（构建失败），升级到 2.4.0 可正常打包
    // （Kotlin 标准库向后兼容，仍满足 okhttp 的 2.2.21 要求）。
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.4.0")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
}

tasks {
    shadowJar {
        archiveBaseName = "RSLB-Lite"

        mergeServiceFiles()
        // configurate-core 与 configurate-yaml 都声明了 ConfigurationFormat 服务文件，
        // 用 INCLUDE 让 ServiceFileTransformer 合并而不是静默丢弃其中一份。
        duplicatesStrategy = DuplicatesStrategy.INCLUDE

        val relocate = listOf(
            "org.spongepowered.configurate" to "com.rserene.chosen.server.libs.configurate",
            // 26.4 起 configurate-yaml 由 GeyserMC 分支提供（包名 org.geysermc.configurate.yaml），
            // 与 core 一起重定位到同一命名空间，避免与服务端自带库冲突。
            "org.geysermc.configurate" to "com.rserene.chosen.server.libs.configurate",
            "okhttp3" to "com.rserene.chosen.server.libs.okhttp",
            "okio" to "com.rserene.chosen.server.libs.okio",
            "com.google.gson" to "com.rserene.chosen.server.libs.gson"
            // 注: kotlin-stdlib（okhttp 运行时依赖）不做重定位，直接以原包名打入 jar；
            // 服务端本身不提供 kotlin，且重定位该类会额外触发 Shadow/ASM 的打包异常。
        )
        relocate.forEach { (from, to) -> relocate(from, to) }

        exclude("META-INF/maven/**")
        exclude("META-INF/versions/**")
        exclude("module-info.class")
        exclude("META-INF/*.kotlin_module")
        exclude("META-INF/kotlin-stdlib.kotlin_module")
        exclude("META-INF/okhttp3.kotlin_module")
    }

    build {
        dependsOn(shadowJar)
    }

    runServer {
        minecraftVersion("26.4.1")
        jvmArgs("-Xms2G", "-Xmx2G")
    }

    processResources {
        val props = mapOf("version" to version)
        // 声明为任务输入，保证修改 version 后 processResources 不会因缓存/增量判断而跳过
        inputs.properties(props)
        filesMatching("plugin.yml") {
            expand(props)
        }
    }
}
