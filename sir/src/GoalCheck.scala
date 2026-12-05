// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.sir

import scala.quoted.*

/** The compile-time whitelist for model-authored goal bodies.
  *
  * A body may compute elaboration-time values with immutable Scala data, call non-recursive local helpers, and register
  * goals with the [[Dsl]] families. It cannot mutate state, loop for side effects, recurse, handle exceptions, import,
  * or reach libraries outside Zaozi and the immutable Scala core. Each violation is reported as a compiler error at its
  * source position together with the construct to use instead.
  */
object GoalCheck:
  inline def verify(inline body: GoalScope ?=> Unit): Unit = ${ verifyImpl('body) }

  private val Loop      =
    "Side-effecting loops are not allowed in SIR goals; register a value table with sweep, forRange or cross, or compute values with map/flatMap/foldLeft."
  private val Register  =
    "Register goals with goal, sweep, forRange or cross; labels are derived from the family and its parameters."
  private val Immutable = "Use immutable Seq, Vector, List, Map or Range values."

  /** Packages whose definitions a body may call. A later, longer prefix in `denied` overrides an allowed prefix. */
  private val allowed = Seq(
    "me.jiuyang.zaozi.",
    "sourcecode.",
    "scala.",
    "java.lang.String",
    "java.lang.Math",
    "java.lang.Integer",
    "java.lang.Long",
    "java.lang.Character",
    "java.lang.Object"
  )

  private val denied = Seq(
    "scala.collection.mutable."                    -> Immutable,
    "scala.collection.concurrent."                 -> Immutable,
    "scala.collection.Iterator"                    -> s"Iterators are stateful. $Immutable",
    "scala.collection.immutable.LazyList"          -> s"Lazy streams may be infinite. $Immutable",
    "scala.collection.immutable.Stream"            -> s"Lazy streams may be infinite. $Immutable",
    "scala.Array"                                  -> s"Arrays are mutable. $Immutable",
    "scala.collection.ArrayOps"                    -> s"Arrays are mutable. $Immutable",
    "scala.concurrent."                            -> "Concurrency is not available in goal bodies.",
    "scala.sys."                                   -> "System access is not available in goal bodies.",
    "scala.io."                                    -> "I/O is not available in goal bodies.",
    "scala.Console"                                -> "I/O is not available in goal bodies.",
    "scala.Predef.print"                           -> "I/O is not available in goal bodies.",
    "scala.Predef.readLine"                        -> "I/O is not available in goal bodies.",
    "scala.Predef.???"                             -> "Every helper needs a definition.",
    "scala.util.Random"                            -> "Goals are deterministic; write the values in a table.",
    "scala.util.Try"                               -> "Exception handling is not available in goal bodies.",
    "scala.util.control."                          -> "Exception handling is not available in goal bodies.",
    "scala.util.Using"                             -> "Resources are not available in goal bodies.",
    "scala.reflect."                               -> "Reflection is not available in goal bodies.",
    "scala.runtime.ScalaRunTime"                   -> "Reflection is not available in goal bodies.",
    "me.jiuyang.zaozi.sir.Gen"                     -> Register,
    "me.jiuyang.zaozi.sir.GoalScope.run"           -> Register,
    "me.jiuyang.zaozi.default.given_SVAApi.Cover"  -> Register,
    "me.jiuyang.zaozi.default.given_SVAApi.Assert" -> "Goal bodies only describe covers.",
    "me.jiuyang.zaozi.default.given_SVAApi.Assume" -> "Goal bodies only describe covers.",
    "java.lang.Object.wait"                        -> "Concurrency is not available in goal bodies.",
    "java.lang.Object.notify"                      -> "Concurrency is not available in goal bodies.",
    "java.lang.Object.getClass"                    -> "Reflection is not available in goal bodies."
  )

  private val deniedNames = Map(
    "foreach"      -> Loop,
    "iterator"     -> s"Iterators are stateful. $Immutable",
    "synchronized" -> "Concurrency is not available in goal bodies.",
    "while"        -> Loop
  )

  def verifyImpl(
    body: Expr[GoalScope ?=> Unit]
  )(
    using Quotes
  ): Expr[Unit] =
    import quotes.reflect.*

    val errors = scala.collection.mutable.LinkedHashMap.empty[(Int, Int, String), Position]
    def fail(pos: Position, message: String): Unit =
      val key = (pos.start, pos.end, message)
      if !errors.contains(key) && errors.size < 20 then errors(key) = pos

    // Definitions introduced by the body itself: local vals, defs, parameters and case classes.
    val local = scala.collection.mutable.Set.empty[Symbol]
    new TreeTraverser:
      override def traverseTree(tree: Tree)(owner: Symbol): Unit =
        tree match
          case d: Definition => local += d.symbol
          case b: Bind       => local += b.symbol
          case _ => ()
        super.traverseTree(tree)(owner)
    .traverseTree(body.asTerm)(Symbol.spliceOwner)

    // Definitions of the body and of the goal module around it (such as `io` and its clock) are not library code.
    val unit = body.asTerm.pos.sourceFile
    def isLocal(sym: Symbol): Boolean =
      local.contains(sym) || local.contains(sym.owner) || sym.pos.exists(_.sourceFile == unit)

    def check(sym: Symbol, pos: Position): Unit =
      if !sym.isNoSymbol && !sym.isPackageDef && !sym.flags.is(Flags.Package) && !isLocal(sym) then
        val name = sym.fullName.replace("$", "")
        deniedNames.get(sym.name) match
          case Some(message) => fail(pos, s"${sym.name} is not allowed. $message")
          case None          =>
            denied.find((prefix, _) => name.startsWith(prefix)) match
              case Some((_, message)) => fail(pos, s"$name is not allowed. $message")
              case None               =>
                if !allowed.exists(name.startsWith) then
                  fail(
                    pos,
                    s"$name is outside the SIR goal vocabulary. Use Zaozi hardware operations and immutable Scala values."
                  )

    // Local helper call graph, used to reject direct and mutual recursion.
    val calls  = scala.collection.mutable.LinkedHashMap.empty[Symbol, scala.collection.mutable.Set[Symbol]]
    val defPos = scala.collection.mutable.Map.empty[Symbol, Position]

    object Checker extends TreeTraverser:
      private var enclosing: List[Symbol] = Nil

      private def reference(sym: Symbol, pos: Position): Unit =
        if local.contains(sym) && sym.isDefDef then enclosing.headOption.foreach(d => calls(d) += sym)
        else check(sym, pos)

      override def traverseTree(tree: Tree)(owner: Symbol): Unit = tree match
        case Inlined(Some(call), bindings, expansion) =>
          // A library inline call: check what is called and the user code passed to it, not its implementation.
          traverseTree(call)(owner)
          bindings.foreach(traverseTree(_)(owner))
          userCode(expansion, owner)
        case _: While                                      => fail(tree.pos, s"while loops are not allowed. $Loop")
        case _: Assign                                     => fail(tree.pos, "Reassignment is not allowed; bind a new val instead.")
        case _: Try                                        => fail(tree.pos, "Exception handling is not available in goal bodies.")
        case _: Return                                     => fail(tree.pos, "return is not allowed; the last expression is the result.")
        case _: Import                                     => fail(tree.pos, "Imports are not allowed; Zaozi and the SIR families are already in scope.")
        case v: ValDef if v.symbol.flags.is(Flags.Mutable) =>
          fail(tree.pos, "var is not allowed; bind a val, or compute the value with map, foldLeft or a table.")
          super.traverseTree(tree)(owner)
        case c: ClassDef                                   =>
          val flags = c.symbol.flags
          if !(flags.is(Flags.Case) || (flags.is(Flags.Module) && c.symbol.companionClass.flags.is(Flags.Case))) then
            fail(tree.pos, "Only case classes can be declared in a goal body.")
          else if !flags.is(Flags.Module) then
            // Case class bodies are generated; only their constructor field types are user code.
            c.constructor.termParamss.flatMap(_.params).foreach(p => traverseTree(p.tpt)(owner))
        case d: DefDef                                     =>
          // Lambdas are synthetic defs: check their bodies but keep calls attributed to the named helper around them.
          val helper = !d.symbol.flags.is(Flags.Synthetic) && !d.symbol.name.startsWith("$anonfun")
          if helper then
            calls.getOrElseUpdate(d.symbol, scala.collection.mutable.Set.empty)
            defPos(d.symbol) = d.pos
            enclosing = d.symbol :: enclosing
          super.traverseTree(tree)(owner)
          if helper then enclosing = enclosing.tail
        case New(tpt) =>
          reference(tpt.tpe.typeSymbol, tree.pos)
        case Ident(_) if tree.symbol.isTerm  =>
          reference(tree.symbol, tree.pos)
        case Select(qualifier, _)            =>
          reference(tree.symbol, tree.pos)
          traverseTree(qualifier)(owner)
        case _: TypeTree | _: TypeBoundsTree => ()
        case _                               => super.traverseTree(tree)(owner)

      /** Find user arguments inside a library inline expansion: they are the inlined trees without a call. */
      private def userCode(tree: Tree, owner: Symbol): Unit =
        new TreeTraverser:
          override def traverseTree(t: Tree)(o: Symbol): Unit = t match
            case Inlined(None, bindings, expansion) =>
              bindings.foreach(Checker.traverseTree(_)(o)); Checker.traverseTree(expansion)(o)
            case _                                  => super.traverseTree(t)(o)
        .traverseTree(tree)(owner)

    Checker.traverseTree(body.asTerm)(Symbol.spliceOwner)

    // Every cycle in the helper call graph is recursion, which could fail to terminate.
    val state = scala.collection.mutable.Map.empty[Symbol, Int]
    def visit(sym: Symbol, path: List[Symbol]): Unit = state.getOrElse(sym, 0) match
      case 1 =>
        val cycle = (sym :: path.takeWhile(_ != sym)).reverse.map(_.name).mkString(" -> ")
        fail(
          defPos.getOrElse(sym, Position.ofMacroExpansion),
          s"Recursive helper $cycle -> ${sym.name} is not allowed; iterate over a finite Range or table instead."
        )
      case 0 =>
        state(sym) = 1
        calls.getOrElse(sym, Nil).foreach(callee => visit(callee, sym :: path))
        state(sym) = 2
      case _ => ()
    calls.keys.foreach(visit(_, Nil))

    for ((_, _, message), pos) <- errors do report.error(s"SIR goal check: $message", pos)
    '{ () }
