package me.jiuyang.syntheke.zaozi

import me.jiuyang.syntheke.GeneratorDefinition
import me.jiuyang.zaozi.{Generator, Parameter}

/** Adapts a Zaozi generator to a Syntheke definition with the same full parameter type. */
def zaozi[FP <: Parameter](generator: Generator[FP, ?, ?, ?]): GeneratorDefinition[FP] =
  ZaoziGenerator(generator)
