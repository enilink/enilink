package net.enilink.platform.web.rest

import net.enilink.komma.core.{BlankNode, IGraph, ILiteral, IReference, LinkedHashGraph, Literal, Statement, URIs}
import org.eclipse.rdf4j.model.impl.{LinkedHashModel, SimpleValueFactory}
import org.eclipse.rdf4j.model.{BNode, IRI, Model, Resource, Value}

import scala.jdk.CollectionConverters._
import scala.jdk.OptionConverters._

/**
 * Converts small graphs between KOMMA and RDF4J, e.g. for parsing and serializing them with Rio.
 */
object RdfConversions {
  private val vf = SimpleValueFactory.getInstance

  def toRdf4j(value: Any): Value = value match {
    case r: IReference if r.getURI != null => vf.createIRI(r.getURI.toString)
    case r: IReference => vf.createBNode(r.toString.stripPrefix("_:"))
    case l: ILiteral if l.getLanguage != null => vf.createLiteral(l.getLabel, l.getLanguage)
    case l: ILiteral if l.getDatatype != null => vf.createLiteral(l.getLabel, vf.createIRI(l.getDatatype.toString))
    case l: ILiteral => vf.createLiteral(l.getLabel)
    case other => vf.createLiteral(String.valueOf(other))
  }

  def toRdf4j(graph: IGraph): Model = {
    val model = new LinkedHashModel
    graph.asScala.foreach { stmt =>
      model.add(toRdf4j(stmt.getSubject).asInstanceOf[Resource], toRdf4j(stmt.getPredicate).asInstanceOf[IRI],
        toRdf4j(stmt.getObject))
    }
    model
  }

  def fromRdf4j(value: Value): AnyRef = value match {
    case iri: IRI => URIs.createURI(iri.stringValue)
    case bnode: BNode => new BlankNode(bnode.getID)
    case literal: org.eclipse.rdf4j.model.Literal => literal.getLanguage.toScala match {
      case Some(lang) => new Literal(literal.getLabel, lang)
      case None => new Literal(literal.getLabel, URIs.createURI(literal.getDatatype.stringValue))
    }
  }

  def fromRdf4j(model: Model): IGraph = {
    val graph = new LinkedHashGraph
    model.asScala.foreach { stmt =>
      graph.add(new Statement(fromRdf4j(stmt.getSubject).asInstanceOf[IReference],
        fromRdf4j(stmt.getPredicate).asInstanceOf[IReference], fromRdf4j(stmt.getObject)))
    }
    graph
  }
}
