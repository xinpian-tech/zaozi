// SPDX-License-Identifier: Apache-2.0
package me.jiuyang.zaozi.fame.snapshot

/** Structured bit-indexed signal name parser (`foo.bar[12]` -> `("foo.bar", 12)`), zero regexes. */
object BitSignalName:
  def parse(name: String): Option[(String, Int)] =
    val len = name.length
    if len < 4 || name.charAt(len - 1) != ']' then None
    else
      val open = name.lastIndexOf('[')
      if open <= 0 || open >= len - 2 then None
      else
        var i   = open + 1
        var acc = 0
        var ok  = true
        while i < len - 1 && ok do
          val c = name.charAt(i)
          if c >= '0' && c <= '9' then acc = acc * 10 + (c - '0')
          else ok = false
          i += 1
        if ok then Some((name.substring(0, open), acc)) else None

  def baseAndBit(name: String): (String, Int) =
    parse(name).getOrElse((name, 0))

/** Unified SystemVerilog identifier validation, escaping, and hierarchical path builder (zero regexes). */
object SvSyntax:
  def isIdentStart(c: Char): Boolean =
    (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '_'

  def isIdentPart(c: Char): Boolean =
    isIdentStart(c) || (c >= '0' && c <= '9') || c == '$'

  def isSimpleIdent(s: String): Boolean =
    if s.isEmpty || !isIdentStart(s.charAt(0)) then false
    else
      var i = 1
      while i < s.length do
        if !isIdentPart(s.charAt(i)) then return false
        i += 1
      true

  def escapeIdent(seg: String): String =
    if isSimpleIdent(seg) then seg else s"\\$seg "

  def hierPath(rootInst: String, relPath: String, sep: Char = '/'): String =
    val segs = relPath.split(sep).filter(_.nonEmpty).map(escapeIdent)
    (rootInst +: segs).mkString(".")

  def sanitizeIdent(raw: String): String =
    val sb = new StringBuilder(raw.length)
    var i  = 0
    while i < raw.length do
      val c = raw.charAt(i)
      if (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' then sb.append(c)
      else sb.append('_')
      i += 1
    sb.toString()

/** Structural Xilinx FPGA Slice BEL -> `.ll` Latch token mapping (UltraScale+ `[A-H]FF[2]?` and 7-series `[A-D]5?FF`).
  */
object FpgaBelModel:
  def belToLlLatch(bel: String): String =
    val dot  = bel.lastIndexOf('.')
    val leaf = (if dot >= 0 then bel.substring(dot + 1) else bel).trim
    if leaf.endsWith("FF2") && leaf.length >= 4 then s"${leaf.dropRight(3)}Q2"
    else if leaf.endsWith("FF") && leaf.length >= 3 then s"${leaf.dropRight(2)}Q"
    else leaf
