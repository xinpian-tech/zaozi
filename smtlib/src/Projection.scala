// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.smtlib

import java.lang.foreign.Arena
import me.jiuyang.smtlib.default.{*, given}
import me.jiuyang.smtlib.parser.{parseSExpr, SExpr}
import me.jiuyang.smtlib.tpe.{BitVector as BV, Referable}
import org.llvm.mlir.scalalib.capi.ir.{*, given}

/** A bit-vector observation that can be saved at elaboration and bound to a solver frame later. */
sealed trait Projection:
  def ports:                                                              Seq[String]
  def bind(session: NativeSession, signal: String => NativeSession.Word): NativeSession.Word
  def json:                                                               ujson.Value

object Projection:
  private def identifier(s: String): Boolean = s.matches("[A-Za-z_][A-Za-z0-9_]*")

  private final case class Port(name: String) extends Projection:
    require(identifier(name), "invalid projected port")
    def ports                                                              = Seq(name)
    def bind(session: NativeSession, signal: String => NativeSession.Word) = signal(name)
    def json                                                               = ujson.Obj("port" -> name)

  def port(name: String): Projection = Port(name)

  private final case class Expression(inputs: Vector[(String, Int)], width: Int, body: String) extends Projection:
    require(width > 0 && inputs.nonEmpty && inputs.forall((n, w) => identifier(n) && w > 0))
    def ports = inputs.map(_._1)
    def bind(session: NativeSession, signal: String => NativeSession.Word): NativeSession.Word =
      val bindings = inputs.zipWithIndex.map { case ((name, expected), i) =>
        val w = signal(name)
        require(w.width == expected, s"projection expects a ${expected}-bit port $name, got ${w.width}")
        s"(arg_$i ${w.term})"
      }
      val result   = session.word(width)
      session(s"(assert (let ((projection_result ${result.term}) ${bindings.mkString(" ")}) $body))")
      result
    def json =
      ujson.Obj("ports" -> ujson.Arr.from(inputs.map((n, w) => ujson.Arr(n, w))), "width" -> width, "relation" -> body)

  // Render one parsed term. Restrict symbols to the unquoted names emitted for bit-vector expressions.
  private def render(e: SExpr): String = e match
    case SExpr.Symbol(s) if s.matches("[a-zA-Z_=+*/<>!-][a-zA-Z0-9_=+*/<>!-]*") => s
    case SExpr.Number(s)                                                        => s
    case SExpr.BitVector(s)                                                     => s
    case SExpr.List(xs)                                                         => xs.map(render).mkString("(", " ", ")")
    case _                                                                      => throw new IllegalArgumentException("invalid SMT projection term")

  def read(v: ujson.Value): Projection = v match
    case ujson.Str(n)                => port(n) // Manifests produced before expression projections.
    case o if o.obj.contains("port") => port(o("port").str)
    case o                           =>
      val inputs = o("ports").arr.map(p => p(0).str -> p(1).num.toInt).toVector
      val terms  = parseSExpr(o("relation").str).get.value
      require(terms.size == 1, "expected one SMT projection term")
      Expression(inputs, o("width").num.toInt, render(terms.head))

  /** Build an observation with the ordinary smtlib bit-vector operators. Arguments follow port order. */
  def on(
    inputs: (String, Int)*
  )(f:      (Arena, Context, Block, SolverContext) ?=> Seq[Referable[BV]] => Referable[BV]
  ): Projection =
    require(inputs.nonEmpty && inputs.forall((n, w) => identifier(n) && w > 0))
    given arena: Arena = Arena.ofConfined()
    try
      given ctx: Context = summon[ContextApi].contextCreateWithThreading(false)
      try
        val text            = new StringBuilder
        given SolverContext = new SolverContext(Some(s => { text ++= s; () }))
        var width           = 0
        solver {
          def declare(name: String, w: Int) =
            given sourcecode.Name.Machine = sourcecode.Name.Machine(name)
            smtValue(BitVector(false, w))
          val args                          = inputs.zipWithIndex.map { case ((_, w), i) => declare(s"arg_$i", w) }
          val expr                          = f(args)
          width = expr._tpe._width
          smtAssert(smtEq(declare("projection_result", width), expr))
        }
        import SExpr.{List as L, Symbol as S}
        val cmds            = parseSExpr(text.result()).get.value
        val assertions      = cmds.collect { case L(Seq(S("assert"), term)) => term }
        require(assertions.size == 1, "expected a pure bit-vector projection")
        val names           = cmds.collect { case L(Seq(S("declare-const"), S(n), _)) => n }.toSet
        require(names == inputs.indices.map(i => s"arg_$i").toSet + "projection_result", "unexpected free SMT variable")
        Expression(inputs.toVector, width, render(assertions.head))
      finally ctx.destroy()
    finally arena.close()
