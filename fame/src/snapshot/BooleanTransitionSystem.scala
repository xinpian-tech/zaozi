// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

import upickle.default.*

import scala.collection.mutable

/** Bit-level combinational DAG operator shared by pre-opt CIRCT RTL and post-opt Vivado funcsim netlists. */
enum BoolOp derives ReadWriter:
  case Const(value: Boolean)
  case Input(index: Int)
  case State(index: Int)
  case Not(a: Int)
  case And(a: Int, b: Int)
  case Or(a: Int, b: Int)
  case Xor(a: Int, b: Int)
  case Mux(sel: Int, t: Int, f: Int)

/** Metadata for a single sequential FF bit in a [[BooleanTransitionSystem]]. */
final case class TsBitSignal(
  name:     String,
  module:   String,
  regBase:  String,
  bitIndex: Int,
  initVal:  Boolean = false)
    derives ReadWriter

/** Generic bit-blasted synchronous transition system used for simulation-signature CEGAR, Z3 1-cycle inductive LEC, and
  * automatic local $k$-cycle BMC retiming inversion across any Zaozi design.
  */
final case class BooleanTransitionSystem(
  name:       String,
  inputs:     Vector[String],
  outputs:    Vector[(String, Int)],
  states:     Vector[TsBitSignal],
  nextStates: Vector[Int],
  nodes:      Vector[BoolOp])
    derives ReadWriter:
  lazy val inputIndex: Map[String, Int] = inputs.zipWithIndex.toMap
  lazy val outputMap:  Map[String, Int] = outputs.toMap
  lazy val stateIndex: Map[String, Int] = states.map(_.name).zipWithIndex.toMap

/** Hash-consed, constant-folding bit-level DAG builder with standard bit-vector operations. */
final class BoolDagBuilder:
  private val ops   = mutable.ArrayBuffer.empty[BoolOp]
  private val cache = mutable.HashMap.empty[BoolOp, Int]

  val False: Int = intern(BoolOp.Const(false))
  val True:  Int = intern(BoolOp.Const(true))

  def size: Int = ops.size

  def result: Vector[BoolOp] = ops.toVector

  def opOf(id: Int): BoolOp = ops(id)

  private def intern(op: BoolOp): Int =
    cache.getOrElseUpdate(
      op, {
        val idx = ops.size
        ops += op
        idx
      }
    )

  def const(v: Boolean): Int = if v then True else False

  def input(idx: Int): Int = intern(BoolOp.Input(idx))

  def state(idx: Int): Int = intern(BoolOp.State(idx))

  def not(a: Int): Int =
    if a == False then True
    else if a == True then False
    else
      ops(a) match
        case BoolOp.Not(x) => x
        case _             => intern(BoolOp.Not(a))

  def and(a: Int, b: Int): Int =
    if a == False || b == False then False
    else if a == True then b
    else if b == True then a
    else if a == b then a
    else if a == not(b) then False
    else
      val (x, y) = if a <= b then (a, b) else (b, a)
      intern(BoolOp.And(x, y))

  def or(a: Int, b: Int): Int =
    if a == True || b == True then True
    else if a == False then b
    else if b == False then a
    else if a == b then a
    else if a == not(b) then True
    else
      val (x, y) = if a <= b then (a, b) else (b, a)
      intern(BoolOp.Or(x, y))

  def xor(a: Int, b: Int): Int =
    if a == False then b
    else if b == False then a
    else if a == True then not(b)
    else if b == True then not(a)
    else if a == b then False
    else if a == not(b) then True
    else
      val (x, y) = if a <= b then (a, b) else (b, a)
      intern(BoolOp.Xor(x, y))

  def mux(sel: Int, t: Int, f: Int): Int =
    if sel == True then t
    else if sel == False then f
    else if t == f then t
    else if t == True && f == False then sel
    else if t == False && f == True then not(sel)
    else if t == True then or(sel, f)
    else if f == False then and(sel, t)
    else if t == False then and(not(sel), f)
    else if f == True then or(not(sel), t)
    else intern(BoolOp.Mux(sel, t, f))

  // ---- Bit-vector helpers (LSB-first: index 0 = bit 0) ----

  def bvConst(value: BigInt, width: Int): Vector[Int] =
    Vector.tabulate(width)(i => const(value.testBit(i)))

  def bvNot(a: Vector[Int]): Vector[Int] = a.map(not)

  def bvAnd(a: Vector[Int], b: Vector[Int]): Vector[Int] = a.zip(b).map((x, y) => and(x, y))

  def bvOr(a: Vector[Int], b: Vector[Int]): Vector[Int] = a.zip(b).map((x, y) => or(x, y))

  def bvXor(a: Vector[Int], b: Vector[Int]): Vector[Int] = a.zip(b).map((x, y) => xor(x, y))

  def bvMux(sel: Int, t: Vector[Int], f: Vector[Int]): Vector[Int] =
    t.zip(f).map((x, y) => mux(sel, x, y))

  def bvAdd(a: Vector[Int], b: Vector[Int], cinInit: Int = False): Vector[Int] =
    val w   = a.size
    val out = Array.ofDim[Int](w)
    var c   = cinInit
    var i   = 0
    while i < w do
      val x  = a(i)
      val y  = b(i)
      val xy = xor(x, y)
      out(i) = xor(xy, c)
      c = or(and(x, y), and(c, xy))
      i += 1
    out.toVector

  def bvSub(a: Vector[Int], b: Vector[Int]): Vector[Int] =
    bvAdd(a, bvNot(b), True)

  def bvEq(a: Vector[Int], b: Vector[Int]): Int =
    a.zip(b).foldLeft(True) { case (acc, (x, y)) => and(acc, not(xor(x, y))) }

  def bvNe(a: Vector[Int], b: Vector[Int]): Int =
    not(bvEq(a, b))

  def bvUlt(a: Vector[Int], b: Vector[Int]): Int =
    // a < b unsigned <=> borrow out of (a - b) == 1 <=> carry out of (a + ~b + 1) == 0
    var c = True
    var i = 0
    while i < a.size do
      val x  = a(i)
      val y  = not(b(i))
      val xy = xor(x, y)
      c = or(and(x, y), and(c, xy))
      i += 1
    not(c)

  def bvUle(a: Vector[Int], b: Vector[Int]): Int = not(bvUlt(b, a))

  def bvSlt(a: Vector[Int], b: Vector[Int]): Int =
    if a.isEmpty then False
    else
      val sa    = a.last
      val sb    = b.last
      // Signed a < b <=> (sa & !sb) | ((sa == sb) & ult(a, b))
      val magLt = bvUlt(a.init, b.init)
      or(and(sa, not(sb)), and(not(xor(sa, sb)), magLt))

  def bvSle(a: Vector[Int], b: Vector[Int]): Int = not(bvSlt(b, a))

  def bvShl(a: Vector[Int], shamt: Vector[Int]): Vector[Int] =
    val w = a.size
    if w == 0 then a
    else
      var cur   = a
      val lim   = math.min(shamt.size, 31)
      for k <- 0 until lim do
        val step    = 1L << k
        val sbit    = shamt(k)
        val shifted =
          if step >= w then Vector.fill(w)(False)
          else
            val s = step.toInt
            Vector.tabulate(w)(i => if i < s then False else cur(i - s))
        cur = bvMux(sbit, shifted, cur)
      val anyHi = shamt.drop(lim).foldLeft(False)(or)
      if anyHi != False then cur = bvMux(anyHi, Vector.fill(w)(False), cur)
      cur

  def bvShr(a: Vector[Int], shamt: Vector[Int], arithmetic: Boolean): Vector[Int] =
    val w = a.size
    if w == 0 then a
    else
      val fillBit = if arithmetic then a.last else False
      var cur     = a
      val lim     = math.min(shamt.size, 31)
      for k <- 0 until lim do
        val step    = 1L << k
        val sbit    = shamt(k)
        val shifted =
          if step >= w then Vector.fill(w)(fillBit)
          else
            val s = step.toInt
            Vector.tabulate(w)(i => if i + s >= w then fillBit else cur(i + s))
        cur = bvMux(sbit, shifted, cur)
      val anyHi   = shamt.drop(lim).foldLeft(False)(or)
      if anyHi != False then cur = bvMux(anyHi, Vector.fill(w)(fillBit), cur)
      cur

  def bvMul(a: Vector[Int], b: Vector[Int]): Vector[Int] =
    val w   = a.size
    var acc = Vector.fill(w)(False)
    for i <- 0 until w do
      val partial = Vector.tabulate(w)(j => if j < i then False else and(a(j - i), b(i)))
      acc = bvAdd(acc, partial)
    acc

  /** Exact bit-blasted unsigned restoring division `(quotient, remainder)`. */
  def bvDivRemU(a: Vector[Int], b: Vector[Int]): (Vector[Int], Vector[Int]) =
    val w = a.size
    if w == 0 then (a, a)
    else
      val q = Array.ofDim[Int](w)
      var r = Vector.fill(w)(False)
      var i = w - 1
      while i >= 0 do
        val hiBit  = r.last
        val rShift = a(i) +: r.init
        val ge     = or(hiBit, not(bvUlt(rShift, b)))
        val diff   = bvSub(rShift, b)
        r = bvMux(ge, diff, rShift)
        q(i) = ge
        i -= 1
      (q.toVector, r)

  /** Exact bit-blasted signed truncating division `(quotient, remainder)` (sign of remainder matches dividend `a`). */
  def bvDivRemS(a: Vector[Int], b: Vector[Int]): (Vector[Int], Vector[Int]) =
    val w = a.size
    if w == 0 then (a, a)
    else
      val zero     = Vector.fill(w)(False)
      val negA     = a.last
      val negB     = b.last
      val absA     = bvMux(negA, bvSub(zero, a), a)
      val absB     = bvMux(negB, bvSub(zero, b), b)
      val (uQ, uR) = bvDivRemU(absA, absB)
      val sQ       = bvMux(xor(negA, negB), bvSub(zero, uQ), uQ)
      val sR       = bvMux(negA, bvSub(zero, uR), uR)
      (sQ, sR)

  /** Builds a truth-table LUT (`O = init[{in(k-1), ..., in(0)}]`) via Shannon decomposition. */
  def lut(init: BigInt, inputs: Vector[Int]): Int =
    def build(level: Int, offset: Int): Int =
      if level < 0 then const(init.testBit(offset))
      else
        val lo = build(level - 1, offset)
        val hi = build(level - 1, offset + (1 << level))
        mux(inputs(level), hi, lo)
    build(inputs.size - 1, 0)
end BoolDagBuilder

/** 64-way word-parallel evaluator for a [[BooleanTransitionSystem]] (`Long` bitmask = 64 simultaneous simulation
  * lanes).
  */
final class BitSimEvaluator(ts: BooleanTransitionSystem):
  private val ops  = ts.nodes.toArray
  private val vals = new Array[Long](ops.length)

  /** Evaluates all combinational nodes given 64-lane `inputVals` and `stateVals`, returning the node value array. */
  def evalCombinational(inputVals: Array[Long], stateVals: Array[Long]): Array[Long] =
    var i = 0
    while i < ops.length do
      ops(i) match
        case BoolOp.Const(v)       => vals(i) = if v then -1L else 0L
        case BoolOp.Input(idx)     => vals(i) = inputVals(idx)
        case BoolOp.State(idx)     => vals(i) = stateVals(idx)
        case BoolOp.Not(a)         => vals(i) = ~vals(a)
        case BoolOp.And(a, b)      => vals(i) = vals(a) & vals(b)
        case BoolOp.Or(a, b)       => vals(i) = vals(a) | vals(b)
        case BoolOp.Xor(a, b)      => vals(i) = vals(a) ^ vals(b)
        case BoolOp.Mux(sel, t, f) =>
          val s = vals(sel)
          vals(i) = (s & vals(t)) | (~s & vals(f))
      i += 1
    vals

  /** Advances 64 lanes by one clock cycle, returning `(nextStateVals, outputVals)`. */
  def step64(inputVals: Array[Long], stateVals: Array[Long]): (Array[Long], Array[Long]) =
    evalCombinational(inputVals, stateVals)
    val ns = new Array[Long](ts.nextStates.size)
    var i  = 0
    while i < ns.length do
      ns(i) = vals(ts.nextStates(i))
      i += 1
    val os = new Array[Long](ts.outputs.size)
    i = 0
    while i < os.length do
      os(i) = vals(ts.outputs(i)._2)
      i += 1
    (ns, os)

  /** Single-lane boolean step (`Boolean` arrays) for concrete Zoomie window forward evaluation. */
  def stepSingle(inputs: Array[Boolean], states: Array[Boolean]): (Array[Boolean], Array[Boolean]) =
    val inL         = Array.tabulate(inputs.length)(i => if inputs(i) then 1L else 0L)
    val stL         = Array.tabulate(states.length)(i => if states(i) then 1L else 0L)
    val (nsL, outL) = step64(inL, stL)
    (nsL.map(v => (v & 1L) != 0L), outL.map(v => (v & 1L) != 0L))
end BitSimEvaluator
