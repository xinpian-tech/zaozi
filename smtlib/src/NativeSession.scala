// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.smtlib

import java.lang.foreign.{Arena, FunctionDescriptor, Linker, MemorySegment, SymbolLookup, ValueLayout}
import me.jiuyang.smtlib.parser.{parseSExpr, SExpr, Z3Status}

/** One native solver context per generation request. Read values from the same model as check-sat and release native
  * allocations even on unknown or error.
  */
final class NativeSession private (arena: Arena, library: String):
  private val ptr                                          = ValueLayout.ADDRESS
  private val lib                                          = SymbolLookup.libraryLookup(
    library,
    arena
  )
  private def bind(name: String, desc: FunctionDescriptor) =
    Linker.nativeLinker().downcallHandle(lib.find(name).orElseThrow(), desc)
  private val mk                                           = bind("Z3_mk_context", FunctionDescriptor.of(ptr, ptr))
  private val free                                         = bind("Z3_del_context", FunctionDescriptor.ofVoid(ptr))
  private val eval                                         = bind("Z3_eval_smtlib2_string", FunctionDescriptor.of(ptr, ptr, ptr))
  private val config                                       = bind("Z3_mk_config", FunctionDescriptor.of(ptr)).invoke().asInstanceOf[MemorySegment]
  private val ctx                                          =
    try mk.invoke(config).asInstanceOf[MemorySegment]
    finally bind("Z3_del_config", FunctionDescriptor.ofVoid(ptr)).invoke(config)
  bind("Z3_set_error_handler", FunctionDescriptor.ofVoid(ptr, ptr)).invoke(ctx, MemorySegment.NULL)

  private[smtlib] def apply(commands: String): String =
    val args = Arena.ofConfined()
    try
      val p      = eval.invoke(ctx, args.allocateFrom(commands)).asInstanceOf[MemorySegment]
      val output = p.reinterpret(Long.MaxValue).getString(0).trim
      require(!output.contains("(error "), s"Z3 rejected the query: $output")
      output
    finally args.close()
  import NativeSession.{Bits, Word}

  def configure(timeoutMillis: Int, seed: Int): Unit =
    require(timeoutMillis > 0 && seed >= 0)
    apply(s"(set-option :timeout $timeoutMillis)(set-option :smt.random_seed $seed)(set-option :sat.random_seed $seed)")

  private var serial = 0
  private def fresh(): String =
    serial += 1
    s"query_word_$serial"

  def word(width: Int): Word =
    val w = Word(fresh(), width)
    apply(s"(declare-const ${w.term} (_ BitVec $width))")
    w

  def observe(w: Word): Word =
    val name = fresh()
    apply(s"(define-fun $name () (_ BitVec ${w.width}) ${w.term})")
    Word(name, w.width)

  def equal(a: Word, b: Word): Unit =
    require(a.width == b.width)
    apply(s"(assert (= ${a.term} ${b.term}))")

  def fix(w: Word, n: Long): Unit =
    require(w.width != 1 || n == 0 || n == 1)
    equal(w, Word.literal(n, w.width))

  def signedRange(w: Word, lo: Long, hi: Long): Unit =
    require(lo <= hi)
    apply(
      s"(assert (and (bvsle ${Word.literal(lo, w.width).term} ${w.term}) (bvsle ${w.term} ${Word.literal(hi, w.width).term})))"
    )

  def exclude(words: Seq[Word], values: Seq[Bits]): Unit =
    require(words.nonEmpty && words.size == values.size)
    val equalities = words.zip(values).map { (w, v) =>
      require(w.width == v.width)
      s"(= ${w.term} ${v.literal})"
    }
    apply(s"(assert (not (and ${equalities.mkString(" ")})))")

  def scoped[A](body: => A): A =
    apply("(push 1)")
    try body
    finally apply("(pop 1)")

  def check(bitBlast: Boolean = false): Z3Status =
    apply(if bitBlast then "(check-sat-using (then simplify solve-eqs bit-blast sat))" else "(check-sat)") match
      case "sat"     => Z3Status.Sat
      case "unsat"   => Z3Status.Unsat
      case "unknown" => Z3Status.Unknown
      case status    => throw new IllegalStateException(s"unexpected SMT result: $status")

  def values(words: Seq[Word]): Vector[Bits] =
    val names    = words.map(_.term)
    require(names.nonEmpty && names.forall(_.matches("[a-zA-Z_][a-zA-Z_0-9]*")), "expected named bit-vectors")
    val response = apply(s"(get-value (${names.mkString(" ")}))")
    val values   = parseSExpr(response).get.value match
      case Seq(SExpr.List(entries)) =>
        entries.map {
          case SExpr.List(Seq(SExpr.Symbol(name), SExpr.BitVector(bits))) => name -> bits
          case other                                                      => throw new IllegalArgumentException(s"unexpected bit-vector value: $other")
        }.toMap
      case _                        => throw new IllegalArgumentException("invalid get-value response")
    require(values.keySet == names.toSet, "incomplete model")
    words.map(w => Bits(values(w.term), w.width)).toVector

  private def close(): Unit = free.invoke(ctx)

object NativeSession:
  final case class Word private[smtlib] (private[smtlib] val term: String, width: Int):
    require(width > 0)
    private[smtlib] def slice(offset: Int, size: Int): Word =
      require(offset >= 0 && size > 0 && offset + size <= width)
      Word(s"((_ extract ${offset + size - 1} $offset) $term)", size)
  private[smtlib] object Word:
    def literal(n: Long, width: Int): Word = Word(s"(_ bv${BigInt(n).mod(BigInt(1) << width)} $width)", width)
    def concat(ws: Seq[Word]):        Word =
      require(ws.nonEmpty)
      if ws.size == 1 then ws.head else Word(s"(concat ${ws.map(_.term).mkString(" ")})", ws.map(_.width).sum)

  final case class Bits private[smtlib] (literal: String, width: Int):
    def unsigned: BigInt = BigInt(literal.drop(2), if literal.startsWith("#x") then 16 else 2)
    def signed:   BigInt = if unsigned.testBit(width - 1) then unsigned - (BigInt(1) << width) else unsigned

  /** Keep one incremental context for checks and model reads in this callback. */
  def use[A](body: NativeSession => A, library: Option[String] = None): A =
    val arena = Arena.ofConfined()
    try
      val session =
        new NativeSession(arena, library.orElse(sys.env.get("Z3_LIB")).getOrElse(System.mapLibraryName("z3")))
      try body(session)
      finally session.close()
    finally arena.close()
