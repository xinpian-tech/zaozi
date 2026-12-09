// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2026 Huang Rui <vowstar@gmail.com>
package me.jiuyang.zaozi.default

import java.nio.file.{Files, StandardCopyOption}
import java.util.concurrent.Executors
import scala.collection.immutable.SortedMap
import scala.collection.mutable
import scala.concurrent.{Await, ExecutionContext, Future}
import scala.concurrent.duration.Duration
import scala.util.DynamicVariable
import scala.util.control.NonFatal

import me.jiuyang.zaozi.*
import org.llvm.circt.scalalib.dialect.firrtl.ModuleDefinitions

object Elaborate:
  /** Bytecode files in the caller's output directory, indexed by circuit name. */
  final case class Result(top: String, modules: SortedMap[String, os.Path])

  private final case class Definition(name: String, owner: AnyRef, hardwareParameter: ujson.Value):
    override def toString: String = s"generator ${owner.getClass.getName.stripSuffix("$")}($hardwareParameter)"

  private[default] val unitDefinitions = new DynamicVariable[Option[ModuleDefinitions]](None)

  /** Registers nested native generators with the enclosing elaboration unit. */
  private[jiuyang] def withDefinitions[A](definitions: ModuleDefinitions)(body: => A): A =
    unitDefinitions.withValue(Some(definitions))(body)

  private val current         = new ThreadLocal[Session]
  private def outputDirectory = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), os.pwd)

  def apply[PARAM <: Parameter, L <: LayerInterface[PARAM], I <: HWInterface[PARAM], P <: DVInterface[PARAM, L]](
    generator: Generator[PARAM, L, I, P],
    parameter: PARAM,
    directory: os.Path = outputDirectory
  ): Result =
    val top = Definition(generator.moduleName(parameter), generator, generator.moduleParameter(parameter))
    run(top, directory) { file =>
      BaseGeneratorHelper.writeMlirbc(top.name, file) { generator.appendModule(parameter) }
    }

  private[default] def generate(name: String, owner: AnyRef, hardwareParameter: ujson.Value)(write: os.Path => Unit)
    : Unit =
    val definition = Definition(name, owner, hardwareParameter)
    Option(current.get()) match
      case Some(session) => session.submit(definition, write)
      case None          =>
        run(definition, outputDirectory)(write)
        ()

  private def run(top: Definition, directory: os.Path)(write: os.Path => Unit): Result =
    os.makeDir.all(directory)
    val staging = os.temp.dir(dir = directory, prefix = ".zaozi-", deleteOnExit = false)
    try
      val threads = Thread.ofPlatform().name("zaozi-elaborate-", 0L).inheritInheritableThreadLocals(false)
      val pool    = Executors.newFixedThreadPool(Runtime.getRuntime.availableProcessors(), threads.factory())
      try
        given ExecutionContext = ExecutionContext.fromExecutor(pool)
        val session            = new Session(directory, staging)
        session.submit(top, write)
        session.awaitCompletion()
        Result(top.name, session.files)
      finally pool.shutdown()
    finally os.remove.all(staging)

  private final class Session(
    directory: os.Path,
    staging:   os.Path
  )(
    using ExecutionContext):
    private val modules = mutable.Map.empty[String, (Definition, os.Path)]
    def files: SortedMap[String, os.Path] = SortedMap.from(modules.view.mapValues(_._2))
    private val tasks   = mutable.Queue.empty[Future[Unit]]
    private var failure = Option.empty[Throwable]

    private def fail(error: Throwable): Unit = synchronized {
      if failure.isEmpty then failure = Some(error)
    }

    private def publish(file: os.Path, write: os.Path => Unit): Unit =
      val temporary = staging / file.last
      write(temporary)
      Files.move(temporary.toNIO, file.toNIO, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)

    def submit(definition: Definition, write: os.Path => Unit): Unit = synchronized {
      if failure.isEmpty then
        modules.get(definition.name) match
          case Some((first, _)) =>
            require(
              (first.owner eq definition.owner) && first.hardwareParameter == definition.hardwareParameter,
              s"FIRRTL module '${definition.name}' is defined by both $first and $definition"
            )
          case None             =>
            val file = directory / s"${definition.name}.mlirbc"
            modules.update(definition.name, (definition, file))
            tasks.enqueue(Future {
              try
                if synchronized(failure.isEmpty) then
                  current.set(this)
                  publish(file, write)
              catch case error: Throwable => fail(error)
              finally current.remove()
            })
    }

    def awaitCompletion(): Unit =
      // Workers submit all children before completing their Future. Only the caller waits.
      def next() = synchronized { if tasks.isEmpty then None else Some(tasks.dequeue()) }
      var task   = next()
      while task.nonEmpty do
        try
          Await.result(task.get, Duration.Inf)
          task = next()
        catch
          case e: InterruptedException => fail(e) // Drain the same worker before releasing staging.
          case NonFatal(e) =>
            fail(e)
            task = next()
      failure.foreach(throw _)
end Elaborate
