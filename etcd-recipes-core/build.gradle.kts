dependencies {
  // api: these types appear in the public API — jetcd's Client and ByteSequence in every
  // recipe, kotlinx-serialization's Json and KSerializer in EtcdCodec, and Flow and suspend
  // functions in io.etcd.recipes.coroutines — so consumers need them on their compile
  // classpath. implementation would publish them at runtime scope only.
  api(libs.jetcd.core)
  api(libs.kotlinx.serialization.json)
  api(libs.kotlinx.coroutines.core)

  // jetcd 0.8.8 mixes two Netty lines: its gRPC wants 4.2 and its Vert.x wants 4.1. Netty 4.2
  // moved netty-codec's classes to new artifacts, so without this the 4.1 netty-codec stays on
  // the classpath beside them, with different versions of the same classes. The BOM aligns Gradle
  // consumers. Maven ignores a dependency's BOM but takes the version nearest the root, so the
  // three modules below, whose own dependencies cover the rest, align Maven consumers.
  api(platform(libs.netty.bom))
  runtimeOnly(libs.netty.codec.http2)
  runtimeOnly(libs.netty.resolver.dns)
  runtimeOnly(libs.netty.handler.proxy)

  // jetcd 0.8.8's Vert.x, 4.5.32, has security advisories that 4.5.38 fixes. vertx-grpc brings in
  // vertx-core at its own version, for Gradle and Maven alike. Without the exclusion it would also
  // take Maven consumers back to the gRPC that Vert.x asks for, 1.65, from the 1.84 that jetcd does.
  runtimeOnly(libs.vertx.grpc) {
    exclude(group = "io.grpc")
  }
  // So does the jackson-core that Vert.x asks for. This reaches Gradle consumers only: as a
  // dependency it would come too near a Maven consumer's root, and could take the place of the
  // version the consumer's own jackson-databind needs (etcd-recipes-jackson's, for one).
  constraints {
    runtimeOnly(libs.jackson.core)
  }

  implementation(libs.guava)
  implementation(libs.common.utils.core)
  implementation(libs.common.utils.guava)
  // The SLF4J API only (through kotlin-logging): the application chooses the logging backend
  implementation(libs.kotlin.logging)

  // The library's tests include a container-based variant that reads result keys written by
  // the runners module. The runners module already depends on the library, so this is a
  // test-only one-way dependency, not a cycle.
  testImplementation(project(":etcd-recipes-test-runners"))
  // Linearizability checks for the recipes' in-memory concurrent state (strategies, the
  // connector's connection state); etcd round trips are covered by the integration tests.
  testImplementation(libs.lincheck)
}
