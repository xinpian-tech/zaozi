package me.jiuyang.syntheke

import java.util.concurrent.{ExecutionException, FutureTask}

/** A root wrapper whose body runs when negotiate is called. */
final class Wrapper[A] private[syntheke] (
  private[syntheke] val moduleName: String,
  private[syntheke] val body:       WrapperScope ?=> A,
  private[syntheke] val loc:        SourceLoc
)(
  using private[syntheke] val boundaryShape: BoundaryShape[A]):
  private var attempt = new Wrapper.Attempt(this)

  /** Share one successful result across callers. A failed attempt can be retried. */
  def negotiate: ResolvedDesign[A] =
    val current = synchronized(attempt)
    try current.result()
    catch
      case failure: ExecutionException =>
        synchronized {
          if attempt eq current then attempt = new Wrapper.Attempt(this)
        }
        throw failure.getCause

private[syntheke] object Wrapper:
  private val running        = new ThreadLocal[Attempt[?]]
  private val dependencyLock = new Object

  private final class Attempt[A](design: Wrapper[A]):
    private val name      = design.moduleName
    private var waitingOn = Option.empty[Attempt[?]]
    private val task      = new FutureTask[ResolvedDesign[A]](() => {
      val previous = running.get()
      running.set(this)
      try Negotiator.build(design)
      finally
        if previous == null then running.remove() else running.set(previous)
    })

    def result(): ResolvedDesign[A] =
      if task.isDone then return task.get()
      val parent = Option(running.get())
      // Register the nested call before running or waiting for it. This also catches cycles across threads.
      parent.foreach { caller =>
        dependencyLock.synchronized {
          val chain = Iterator.unfold(Option[Attempt[?]](this))(_.map(a => (a, a.waitingOn))).toVector
          if chain.contains(caller) then
            fail(s"cyclic design negotiation: ${(caller +: chain).map(_.name).mkString(" -> ")}", design.loc)
          caller.waitingOn = Some(this)
        }
      }
      try
        task.run()
        task.get()
      finally parent.foreach(caller => dependencyLock.synchronized { caller.waitingOn = None })
