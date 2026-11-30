# Zaozi

Zaozi is an experimental project aimed at rewriting Chisel in pure Scala 3.
It will not replace Chisel, but provide a minimized solution to create an plugable eDSL in Scala 3.
The goal of this project is providing an eDSL frontend framework for hardware designs. 

## Requirements

Zaozi compiles with `--release 25` (classfile major version `69`), so **JDK 25 is the minimum runtime and the only supported development JDK**. The supported setup path is `nix develop` against this repository's `flake.nix`, which provisions JDK 25 (`nixpkgs.jdk25`), Mill 1.1.2 (with `mill.jre = jdk25`), Scala 3.7.4, scala-cli 1.12.1, jextract (May 2025 source, built on JDK 25), MLIR / CIRCT, lit, and z3.

When the Mill toolchain or its dependencies change, regenerate the locked Maven
repository from the project root:

```bash
nix develop -c ./bump-mill-lock.sh
```

## Project Structure

- **mlirlib**:
A Java module that maintains all MLIR C-API definitions.
It can be a generic layer for any MLIR infrastructure in Scala 3.

- **circtlib**:
A Java module that maintains all CIRCT C-API definitions, currently mainly for Firrtl.
Developers adding new dialects to Zaozi should expose them in CIRCT and include them here.

- **zaozi**:
The core DSL implementation, encompassing the type system and build entries.
It focuses on module-level construction, allowing modules to implement specific interfaces without extending from a base class.

### Generate stimuli with SIR

`Gen` takes a clocked Zaozi expression and declares a named cover through `SVAApi`. For example, `Gen(io.valid, "seen", count = 4, distinctBy = Seq("sample"))` asks for up to four traces with distinct endpoint values of `sample`. The DUT binding must expose `sample` as a port. The `smtlib` module provides the single-clock transition model and the native Z3 session. SIR applies the reset sequence and transaction prefix, reads each witness, and excludes its projection before asking for the next trace.

Call `prepare` on the generator returned by `Gen.elaborate` to compile the finite cover monitor. At generation time, supply the RTL that connects the DUT to that monitor, the clock and endpoint names, and the transaction driver. SIR includes the monitor source automatically.

```scala
val generator = elaborated.prepare(drivenPorts, timing)
val result = generator.generate("seen", prefix = Seq(0), budget = 12) { goal =>
  BoundDesign("top", "clk", "hit", Seq(dut, wrapper), driver)
}
```

The wrapper instantiates `goal.monitorModule` and connects its `seen` output to `hit`. The current driver supplies one 32-bit integer per transaction. It observes the endpoint after the last rising edge while the last input is still driven. The returned result and `seen/stimulus.json` contain the input suffixes, their projections and the reason enumeration stopped. Use `StimulusGenerator.open` to resume a prepared elaboration in another process. [Generation API](zaozi/src/sir/StimulusGenerator.scala) · [Executable example](zaozi/tests/src/SIRSpec.scala)

## Design Philosophy

Zaozi emphasizes a modular and minimalistic approach, delegating build processes to MLIR via C-API.

This strategy reduces JVM memory usage by avoiding local AST storage and eliminates serialization overhead by directly binding MLIR values to Scala values via the MLIR C-API.

Additionally, Zaozi separates the eDSL API declaration with Scala 3 `given` pattern, supporting swap APIs implementation through `given` a type class.

## Licensing

The project is licensed under the Apache License 2.0.

© Jiuyang Liu <liu@jiuyang.me>. All Rights Reserved.
