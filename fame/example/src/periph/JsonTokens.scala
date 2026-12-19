// SPDX-License-Identifier: Apache-2.0
// SPDX-FileCopyrightText: 2025-2026 Zaozi Contributors
package me.jiuyang.zaozi.fame.example.periph

import upickle.default.ReadWriter

private[example] def jsonTokens[T: ReadWriter](name: String): mainargs.TokensReader.Simple[T] =
  new mainargs.TokensReader.Simple[T]:
    def shortName = name
    def read(strs: Seq[String]): Either[String, T] =
      try Right(upickle.default.read[T](strs.last))
      catch case e: Exception => Left(e.getMessage)
