import Dependencies._

ThisBuild / scalaVersion     := "3.8.4"
ThisBuild / version          := "1.0.0-dev"
ThisBuild / organization     := "com.cloud-apim"
ThisBuild / organizationName := "Cloud-APIM"

// backup repository of the otoroshi releases, for the ones Maven Central did not get because of its publishing limits
ThisBuild / resolvers += "otoroshi" at "https://repository.cloud-apim.com"

lazy val jackson = Seq(
  ExclusionRule("com.fasterxml.jackson"),
  ExclusionRule("com.fasterxml.jackson.core", "jackson-core"),
  ExclusionRule("com.fasterxml.jackson.core", "jackson-databind"),
  ExclusionRule("com.fasterxml.jackson.core", "jackson-datatypes"),
  ExclusionRule("com.fasterxml.jackson.core", "jackson-annotations"),
)

lazy val slf4j = Seq(
  ExclusionRule("org.slf4j"),
  ExclusionRule("ch.qos.logback")
)

// everything listed here is already on the otoroshi classpath at runtime, in the exact same
// version, so the copy provided by otoroshi wins and we avoid shipping duplicate classes in
// the assembly. all of it is scala 3 on both sides now.
lazy val other = Seq(
  ExclusionRule("org.scala-lang"),
  // play-json moved from com.typesafe.play to org.playframework with play 3
  ExclusionRule("org.playframework"),
  ExclusionRule("io.opentelemetry"),
  ExclusionRule("com.github.blemale"),
  ExclusionRule("com.comcast"),
  ExclusionRule("org.typelevel"),
  ExclusionRule("org.apache.commons", "commons-text"),
)

lazy val all = jackson ++ slf4j ++ other

// Threat Studio is built by vite (ui/threat-studio, `mise run studio:build`) into the resources, and the build is not
// committed: a jar without it would serve an empty studio page
lazy val studioBuildCheck = taskKey[Unit]("fails when the Threat Studio front is not built in the resources")

lazy val root = (project in file("."))
  .settings(
    name := "otoroshi-waf-extension",
    scalacOptions ++= Seq(
      "-deprecation",
      "-feature",
      "-unchecked",
      "-Wunused:all",
      // the wasm4s "bundle" jar (transitive, provided) vendors an older scala 3 stdlib where
      // `scala.caps` is an object while scala-library 3.8.4 declares it as a package. otoroshi
      // itself silences the very same warning.
      "-Wconf:msg=package scala contains object and package with same name:s",
    ),
    libraryDependencies ++= Seq(
      // 18.0.0-dev is the locally published otoroshi, for the extensible analytics projections that
      // OPS-1 needs. back to a released version once they ship.
      "fr.maif" %% "otoroshi" % "18.3.0" % "provided",
      "com.cloud-apim" %% "seclang-engine" % "2.5.2" excludeAll (all: _*),
      "com.cloud-apim" %% "seclang-engine-coreruleset" % "2.5.3" excludeAll (all: _*),
      munit % Test,
      // the crowdsec integration suite drives a real Local API in a container; it skips itself
      // when no docker daemon is reachable, so `sbt test` stays runnable without one
      testcontainers % Test
    ),
    // otoroshi discovers extensions and plugins by scanning the classpath reflectively, which the
    // layered test class loader defeats: the extension's own classes live in a layer the scan
    // cannot see
    Test / classLoaderLayeringStrategy := ClassLoaderLayeringStrategy.Flat,
    assembly / test  := {},
    studioBuildCheck := {
      val manifest = (Compile / resourceDirectory).value / "cloudapim" / "extensions" / "waf" / "studio" / "manifest.json"
      if (!manifest.exists()) {
        throw new sbt.internal.util.MessageOnlyException(
          s"Threat Studio is not built ($manifest is missing): run `mise run studio:build`, or `npm install && npm run build` in ui/threat-studio"
        )
      }
    },
    // checked before anything else runs: a fresh checkout fails at once, not after a full compile. The jar is then
    // built by the task of sbt-assembly (the one `assembly` has by default), as `assembly` can not refer to itself here
    assembly := Def.sequential(studioBuildCheck, sbtassembly.Assembly.assemblyTask(assembly)).value,
    assembly / assemblyJarName := "otoroshi-waf-extension-assembly_3-dev.jar",
    // otoroshi already provides the exact same scala3-library at runtime, no need to ship a
    // second copy of the whole stdlib in the plugin jar
    assembly / assemblyPackageScala / assembleArtifact := false,
    assembly / assemblyMergeStrategy := {
      case PathList(ps @ _*) if ps.contains("module-info.class") => MergeStrategy.first
      case x =>
        val oldStrategy = (assembly / assemblyMergeStrategy).value
        oldStrategy(x)
    }
  )
