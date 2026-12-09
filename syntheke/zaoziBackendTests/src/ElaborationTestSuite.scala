package me.jiuyang.syntheke.circt

import me.jiuyang.syntheke.ResolvedDesign
import utest.TestSuite

abstract class ElaborationTestSuite extends TestSuite:
  private lazy val builds = os.temp.dir()

  protected def freshOutputDir(): os.Path = os.temp.dir(dir = builds, deleteOnExit = false)

  protected def elaborateDesigns(roots: Seq[ResolvedDesign[?]], workingDir: os.Path = freshOutputDir()) =
    val directory = os.Path(sys.env.getOrElse("ZAOZI_OUTDIR", ""), workingDir)
    val units     = os.dynamicPwd.withValue(workingDir)(Elaborator.elaborate(roots))
    (directory = directory, units = units)

  protected def unitFiles(directory: os.Path, unit: ujson.Obj): Vector[os.Path] =
    val circuit = directory / unit("circuit").str
    unit("files").arr.iterator.map(name => circuit / name.str).toVector

  override def utestAfterAll(): Unit = os.remove.all(builds)
