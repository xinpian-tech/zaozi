#import "common.typ": *

#let units = cetz.canvas(length: 1cm, {
  import cetz.draw: *
  // two designs instantiate one shared design
  let design(p, name) = {
    rect((p.at(0) - 0.6, p.at(1) - 0.3), (p.at(0) + 0.6, p.at(1) + 0.3), radius: 2pt, stroke: 0.7pt + c-hier)
    content(p, code(name))
  }
  design((0.8, 3.2), "A"); design((2.8, 3.2), "B"); design((1.8, 1.4), "S")
  arrow((0.95, 2.85), (1.6, 1.75), paint: c-hier, thickness: 0.7pt)
  arrow((2.65, 2.85), (2.0, 1.75), paint: c-hier, thickness: 0.7pt)

  // Each column is one unit's metadata, in the order returned for roots A and B.
  let file(p, label, fill) = {
    rect((p.at(0), p.at(1) - 0.17), (p.at(0) + 2.0, p.at(1) + 0.17), fill: fill, stroke: 0.4pt)
    content((p.at(0) + 0.08, p.at(1)), anchor: "west", text(size: 6pt, font: "DejaVu Sans Mono", label))
  }
  let unit(x, name, gens, dependencies) = {
    content((x, 4.0), anchor: "west", code(name))
    file((x, 3.5), name + ".mlirbc", rgb("#e3d5b8"))
    for (i, g) in gens.enumerate() { file((x, 3.1 - i * 0.4), g + ".mlirbc", c-fill) }
    content((x, 2.15), anchor: "west", code(dependencies))
  }
  for (y, label) in ((4.0, "circuit"), (3.5, "files"), (2.15, "dependencies")) {
    content((3.75, y), anchor: "west", code(label))
  }
  unit(5.8, "S", ("K", "L"), "[]")
  unit(8.2, "A", ("G",), "[\"S\"]")
  unit(10.6, "B", ("H",), "[\"S\"]")

  // a build links A's files, S stays external, and lowers the result
  rect((8.2, 0.7), (9.6, 1.5), radius: 2pt, stroke: 0.7pt)
  content((8.9, 1.1), code("firld"))
  arrow((9.4, 2.88), (9.4, 1.55), paint: luma(60), thickness: 0.7pt)
  rect((10.0, 0.7), (11.4, 1.5), radius: 2pt, stroke: 0.7pt)
  content((10.7, 1.1), code("firtool"))
  arrow((9.65, 1.1), (9.95, 1.1), paint: luma(60), thickness: 0.7pt)
  for i in range(3) { rect((11.8 + i * 0.12, 0.7 - i * 0.12), (12.8 + i * 0.12, 1.5 - i * 0.12), fill: white, stroke: 0.5pt) }
  content((12.5, 1.0), code(".sv"))
  arrow((11.45, 1.1), (11.75, 1.1), paint: luma(60), thickness: 0.7pt)
})
