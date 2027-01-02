import java.security.MessageDigest
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.3.10"
}

group = "com.kilombino.kilowallet"
version = "0.16.8"

kotlin {
    jvmToolchain(17)
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

// The wallet's own code, from the Kilowallet submodule: one source of truth, so the server and
// the app derive the same addresses and sign the same way (unified sighash 0x21, PSBT checks).
sourceSets {
    main {
        kotlin {
            srcDir("src/main/kotlin")
            srcDir("kilowallet/app/src/main/java")
            include("com/kilombino/kilowallet/**")
            include("com/kilombino/pyblockwatch/crypto/**")
            include("com/kilombino/pyblockwatch/ark/ArkNativeStub.kt") // no Ark engine library here: Kotlin signing
            include("com/kilombino/pyblockwatch/chain/TorStub.kt") // no Tor here: the relay directly
            // Coinjoin: the app's own protocol code, so this server meets phones and Kilojoin nodes in the same pools.
            include("com/kilombino/pyblockwatch/coinjoin/BlindRsa.kt")
            include("com/kilombino/pyblockwatch/coinjoin/CoinjoinTx.kt")
            include("com/kilombino/pyblockwatch/coinjoin/Nip44.kt")
            include("com/kilombino/pyblockwatch/coinjoin/NostrEvent.kt")
            include("com/kilombino/pyblockwatch/coinjoin/PoolSession.kt")
            include("com/kilombino/pyblockwatch/coinjoin/Protocol.kt")
            include("com/kilombino/pyblockwatch/coinjoin/RelayClient.kt")
            include("com/kilombino/pyblockwatch/coinjoin/RelayPool.kt") // several Kilojoin relays as one (1.7.8)
            include("com/kilombino/pyblockwatch/coinjoin/KjRelays.kt") // the relay list (kept by Coinjoin.kt here)
            include("com/kilombino/pyblockwatch/net/Socks5.kt") // RelayClient's SOCKS5 with isolation (1.7.0)
            include("com/kilombino/pyblockwatch/data/JoinMarket.kt")
            // 🫙 JAM (the app's third wallet): its jar coins and maker earnings, the app's JamLedger as is;
            // the few Scanner names it reads are in src/main/kotlin/.../data/ScannerStub.kt.
            include("com/kilombino/pyblockwatch/data/JamLedger.kt")
            include("com/kilombino/pyblockwatch/data/ScannerStub.kt")
            include("com/kilombino/pyblockwatch/data/MovementRegistry.kt") // 1.8.9: JoinBlaket marks its CoinJoins (never set up here: no-op)
            include("com/kilombino/pyblockwatch/ui/i18n/I18nStub.kt") // JoinMarket.jarName's I18n.keep (1.8.0)
            // PAY THROUGH JOINBLAKET (1.6.0): the app's JoinMarket taker, as is, and the market feed of the send screen.
            // Its Electrum lookup is not used here (the node by RPC is): ElectrumStub.kt stands in for the client.
            include("com/kilombino/pyblockwatch/joinblaket/**")
            include("com/kilombino/pyblockwatch/coinjoin/JoinBlaketMarket.kt")
            include("com/kilombino/pyblockwatch/chain/ElectrumStub.kt")
            include("com/kilombino/pyblockwatch/data/JamWatchStub.kt")
            // 🤖 ROBLO (the app since 1.7.0): the Roblosats client's bridge, its network (Tor, a circuit
            // per robot) and its store, as the app has them; the page is shown by this server's web
            // (Roblo.kt), the few Android names they touch are stubs in src/main/kotlin/android.
            include("com/kilombino/pyblockwatch/roblo/RobloBridge.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloNet.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloStore.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloWallet.kt")
            include("com/kilombino/pyblockwatch/net/HttpLite.kt")
            include("com/kilombino/pyblockwatch/net/WsClient.kt")
            include("android/**")
            include("com/kilombino/pyblockwatch/data/SecretBoxServerStub.kt") // RobloStore.of names it; never used here
        }
    }
    test {
        kotlin {
            srcDir("src/test/kotlin")
            // The app's own coinjoin tests that need nothing of Android: a local relay and the async rounds (Kilojoin v6).
            srcDir("kilowallet/app/src/test/java")
            include("com/kilombino/kilowallet/**")
            include("com/kilombino/pyblockwatch/coinjoin/TestRelay.kt")
            include("com/kilombino/pyblockwatch/coinjoin/TestChain.kt")
            include("com/kilombino/pyblockwatch/coinjoin/AsyncRoundsTest.kt")
            include("com/kilombino/pyblockwatch/coinjoin/AsyncRoundsE2ETest.kt")
            // The taker's tests and vectors (not the two that need the app's Electrum client).
            include("com/kilombino/pyblockwatch/joinblaket/**")
            exclude("com/kilombino/pyblockwatch/joinblaket/ChainLookupTest.kt")
            exclude("com/kilombino/pyblockwatch/joinblaket/JoinBlaketLiveTest.kt")
            include("com/kilombino/pyblockwatch/coinjoin/JoinBlaketMarketTest.kt")
            // ROBLO: the app's own tests of the bridge, its network, store and wallet requests, and the sockets under them.
            include("com/kilombino/pyblockwatch/roblo/RobloBridgeTest.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloNetTest.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloStoreTest.kt")
            include("com/kilombino/pyblockwatch/roblo/RobloWalletTest.kt")
            include("com/kilombino/pyblockwatch/net/**")
        }
        resources {
            srcDir("kilowallet/app/src/test/resources")
            include("joinblaket/**")
        }
    }
}

dependencies {
    implementation("org.json:json:20240303")
    // The JoinBlaket taker runs on coroutines (the app uses the Android flavour of the same library).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    testImplementation(kotlin("test"))
    // The app's tests are JUnit 4; they run here on the JUnit Platform's vintage engine.
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.10.2")
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed", "skipped"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}

// The Roblosats client of the ROBLO tab: pinned in the Kilowallet submodule (roblo-client/CLIENT, the
// app's own pin), built beforehand into roblo-bin/ by scripts/fetch-roblo-client.sh and checked
// against that pin here, so the server shows byte for byte the client the app shows.
val robloPin: Map<String, String> = file("kilowallet/roblo-client/CLIENT").readLines()
    .filter { '=' in it }.associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
val robloZip = file("roblo-bin/" + robloPin.getValue("file"))
val verifyRobloClient by tasks.registering {
    inputs.file(robloZip)
    doLast {
        require(robloZip.isFile) { "Missing ${robloZip.path}: run scripts/fetch-roblo-client.sh" }
        val sha = MessageDigest.getInstance("SHA-256").digest(robloZip.readBytes()).joinToString("") { "%02x".format(it) }
        require(sha == robloPin.getValue("sha256")) { "${robloZip.name} is $sha, the pin says ${robloPin.getValue("sha256")}" }
    }
}

// The web page speaks the app's languages: its translation tables, straight from the Kilowallet submodule.
tasks.processResources {
    dependsOn(verifyRobloClient)
    from("kilowallet/app/src/main/assets/i18n") { into("web/i18n") }
    from(robloZip) { rename { "roblo-client.zip" } }
    from("kilowallet/roblo-client/CLIENT") { rename { "roblo-client.pin" } }
}

// One self-contained jar for the container.
tasks.register<Jar>("fatJar") {
    archiveFileName.set("kilowallet-server.jar")
    manifest { attributes("Main-Class" to "com.kilombino.kilowallet.MainKt", "Implementation-Version" to project.version.toString()) }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
    from(sourceSets.main.get().output)
    from(configurations.runtimeClasspath.get().map { if (it.isDirectory) it else zipTree(it) })
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
