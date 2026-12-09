#import "common.typ": *

#let planning = cetz.canvas(length: 1cm, {
  import cetz.draw: *
  mod((0, 0), (15, 4.0), [`w` (parent wrapper)])
  mod((0.5, 0.5), (5.5, 3.2), [`sender` (wrapper)])
  mod((9.5, 0.5), (14.5, 3.2), [`receiver` (wrapper)])
  mod((1.0, 1.0), (3.0, 2.4), [`a`], bg: c-fill)
  mod((12.0, 1.0), (14.0, 2.4), [`b`], bg: c-fill)
  pin((3.0, 1.7), label: "x")
  pin((5.5, 1.7), label: "tx")
  pin((9.5, 1.7), label: "rx", inside: "east")
  pin((12.0, 1.7), label: "y", inside: "east")
  arrow((3.15, 1.7), (5.35, 1.7))
  arrow((5.65, 1.7), (9.35, 1.7), thickness: 1.6pt)
  arrow((9.65, 1.7), (11.85, 1.7))
})
