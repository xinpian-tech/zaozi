package me.jiuyang.syntheke

import upickle.default.writeJs

object Export:

  private def loc(l: SourceLoc): ujson.Value =
    ujson.Obj("file" -> ujson.Str(l._1.value.replace('\\', '/')), "line" -> ujson.Num(l._2.value))

  private def declared(domain: DomainRef[?]): ujson.Value =
    ujson.Obj(
      "id"         -> writeJs(domain.id),
      "kind"       -> ujson.Str(domain.kind.name),
      "references" -> writeJs(domain.references.map(_.id)),
      "loc"        -> loc(domain.loc)
    )

  private[syntheke] def encodeTopology(spec: DesignSpec): ujson.Obj =
    ujson.Obj(
      "modules" -> ujson.Arr.from(spec.modules.valuesIterator.map {
        case w: WrapperModuleSpec      =>
          ujson.Obj(
            "id"         -> writeJs(w.id),
            "kind"       -> ujson.Str("wrapper"),
            "moduleName" -> ujson.Str(w.moduleName),
            "children"   -> writeJs(spec.childNames),
            "loc"        -> loc(w.loc)
          )
        case b: BoundaryModuleSpec     =>
          ujson.Obj(
            "id"     -> writeJs(b.id),
            "kind"   -> ujson.Str("boundary"),
            "target" -> writeJs(b.target),
            "loc"    -> loc(b.loc)
          )
        case g: GeneratorModuleSpec[?] =>
          ujson.Obj(
            "id"        -> writeJs(g.id),
            "kind"      -> ujson.Str("generator"),
            "generator" -> ujson.Str(g.definition.name),
            "nodes"     -> ujson.Arr.from(g.nodes.map { n =>
              ujson.Obj(
                "id"        -> writeJs(ModuleNodeId(g.id, n.name)),
                "direction" -> ujson.Str(n.direction.toString.toLowerCase),
                "reads"     -> writeJs(n.computation.reads),
                "loc"       -> loc(n.loc)
              )
            }),
            "loc"       -> loc(g.loc)
          )
      }),
      "binds"   -> ujson.Arr.from(spec.binds.map { b =>
        ujson.Obj("id" -> writeJs(b.id), "loc" -> loc(b.loc))
      }),
      "domains" -> ujson.Arr.from(spec.domains.map(declared))
    )

  /** Declared domains, parent-supplied inputs and the pending checks grouped by connection. */
  def domains(resolved: ResolvedDesign[?]): ujson.Value =
    ujson.Obj(
      "domains"            -> ujson.Arr.from(resolved.spec.domains.map { domain =>
        val value = declared(domain)
        domain.properties.foreach(p => value("properties") = domain.kind.encodeProperties(p))
        value
      }),
      "inputs"             -> ujson.Arr.from(resolved.domainInputs.map { input =>
        ujson.Obj("id" -> writeJs(input.id), "kind" -> ujson.Str(input.kind.name), "loc" -> loc(input.loc))
      }),
      "pendingConnections" -> ujson.Arr.from(resolved.pendingConnections.map { c =>
        ujson.Obj(
          "bind"    -> writeJs(c.bind.id),
          "checks"  -> ujson.Arr.from(c.checks.map(ujson.Str(_))),
          "domains" -> writeJs(c.edge.domainRefs.map(_.id)),
          "loc"     -> loc(c.bind.loc)
        )
      })
    )

  private[syntheke] def encodeEdge(edge: ResolvedEdge[?]): ujson.Obj =
    val writers       = edge.protocol.writers
    ujson.Obj(
      "id"       -> writeJs(edge.bind.id),
      "down"     -> writers.down(edge.down),
      "up"       -> writers.up(edge.up),
      "edge"     -> writers.edge(edge.value),
      "portType" -> writeJs(edge.portType)
    )

  def plan(resolved: ResolvedDesign[?]): ujson.Value =
    def endpoint(e: LocalEndpoint):       ujson.Value = e match
      case LocalEndpoint.ThisPort(name)        => ujson.Obj("port" -> ujson.Str(name))
      case LocalEndpoint.ChildPort(inst, port) => ujson.Obj("instance" -> ujson.Str(inst), "port" -> ujson.Str(port))
    ujson.Obj(
      "publishedProbes"       -> ujson.Arr.from(resolved.probeCatalog.nodes.map { probe =>
        ujson.Obj(
          "id"        -> writeJs(probe.id),
          "source"    -> writeJs(probe.port.id),
          "reference" -> writeJs(probe.port.reference)
        )
      }),
      "probeInputsByObserver" -> ujson.Obj.from(
        resolved.generatorModules
          .filter(_.observedPorts.nonEmpty)
          .map(observer => observer.spec.id.toString -> writeJs(observer.observedPorts))
          .sortBy(_._1)
      ),
      "ports"                 -> ujson.Arr.from(resolved.portPlans.map { p =>
        ujson.Obj(
          "direction" -> ujson.Str(p.direction.toString.toLowerCase),
          "name"      -> ujson.Str(p.name),
          "portType"  -> writeJs(p.portType),
          "loc"       -> loc(p.loc)
        )
      }),
      "wires"                 -> ujson.Arr.from(resolved.wirePlans.map { w =>
        ujson.Obj(
          "from" -> endpoint(w.from),
          "to"   -> endpoint(w.to),
          "kind" -> ujson.Str(w.kind.toString),
          "loc"  -> loc(w.loc)
        )
      })
    )
