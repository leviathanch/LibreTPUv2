// Versions mirror chipsalliance/chisel-template main (Chisel 7.17.0 / Scala 2.13.18).
ThisBuild / version      := "0.1.0"
ThisBuild / scalaVersion := "2.13.18"
ThisBuild / organization := "com.libresilicon"

val chiselVersion = "7.17.0"

lazy val root = (project in file("."))
  .settings(
    name := "libretpuv2",
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % chiselVersion,
      "org.scalatest" %% "scalatest" % "3.2.19" % Test,
    ),
    scalacOptions ++= Seq(
      "-language:reflectiveCalls",
      "-deprecation",
      "-feature",
      "-Xcheckinit",
      "-Ymacro-annotations",
    ),
    addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % chiselVersion cross CrossVersion.full),
  )
