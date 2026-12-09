package me.jiuyang.syntheke.circt

import scala.collection.mutable

import me.jiuyang.syntheke.*

private[circt] object Compilation:
  def order(roots: Seq[ResolvedDesign[?]]): Vector[ResolvedDesign[?]] =
    val depths = mutable.Map.empty[ResolvedDesign[?], Int]
    def depth(design: ResolvedDesign[?]): Int = depths.getOrElseUpdate(
      design,
      design.dependencies.iterator.map((_, child) => depth(child) + 1).maxOption.getOrElse(0)
    )
    roots.foreach(depth)
    depths.iterator.toVector.sortBy { (design, level) =>
      val root = design.spec.root
      (level, root.moduleName, root.loc.show)
    }.map(_._1)
