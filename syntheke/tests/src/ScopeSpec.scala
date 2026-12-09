package examples.scopes

import me.jiuyang.syntheke.*
import scala.compiletime.testing.typeChecks
import utest.*

object ScopeSpec extends TestSuite:
  val tests = Tests {
    test("external helpers use the two public scopes") {
      assert(typeChecks("""
        def connect[P <: Protocol](sink: InwardPort[P], source: OutwardPort[P])(using WrapperScope): Unit =
          sink <-- source
      """))
      assert(typeChecks("def configure[FP](p: FP)(using GeneratorScope[FP]): Unit = parameters(_ => Right(p))"))
      assert(!typeChecks("type Raw = BuildContext[?]"))
      assert(!typeChecks("type Raw = BuildMode"))
      assert(!typeChecks("type Raw = WrapperMode"))
      assert(!typeChecks("type Raw = GeneratorMode[Int]"))
    }

    test("probe selectors can be shared across generator parameter types") {
      val trace       = ProbeContract()
      val selectTrace = trace.from((_, _) => Right(Some("trace")))
      val wideTrace   = trace.from[Int]((width, _) => Right(Option.when(width >= 8)("trace")))
      assert(typeChecks("""def publish[FP](using GeneratorScope[FP]): Unit = probe("signal", selectTrace)"""))
      assert(typeChecks("""def publish(using GeneratorScope[Int]): Unit = probe("signal", wideTrace)"""))
      assert(!typeChecks("""def publish(using GeneratorScope[String]): Unit = probe("signal", wideTrace)"""))
    }

    test("external helpers use directional node drafts and ports") {
      assert(typeChecks("""
        def relay[FP](p: Protocol)(up: p.Up)(using GeneratorScope[FP]): (p.Inward, p.Outward) =
          val sink: p.InwardDraft = inward(p)
          val source: p.OutwardDraft = outward(p)
          val in = sink.fixed(up)
          (in, source.derive(in)(Right(_)))
      """))
      assert(typeChecks("def describe(p: Port[?], e: EdgeView): (ModuleNodeId, p.protocol.Edge) = (p.id, e(p))"))
      assert(!typeChecks("type Handle = me.jiuyang.syntheke.NodeHandle[?]"))
      assert(!typeChecks("type Draft = me.jiuyang.syntheke.NodeDraft[?]"))
    }

    test("external callers use concrete module declarations") {
      assert(typeChecks("def root(d: DesignSpec): WrapperModuleSpec = d.root"))
      assert(typeChecks("def spec[FP](m: ResolvedGeneratorModule[FP]): GeneratorModuleSpec[FP] = m.spec"))
      assert(!typeChecks("type Parent = me.jiuyang.syntheke.ModuleSpec"))
    }
  }
