package net.enilink.platform.ldp.snippet

import net.enilink.komma.core.IReference
import net.enilink.komma.model.{IModel, IObject}
import net.enilink.platform.ldp.Attachments
import net.enilink.platform.lift.snippet.Rdf
import net.enilink.platform.lift.util.Globals
import net.liftweb.http.S
import net.liftweb.util.Helpers

import scala.xml.NodeSeq

/**
 * Download URLs of files, used like the [[Rdf]] snippet within an RDF context:
 * {{{
 * <a data-lift="files.url?to=href">…</a>
 * }}}
 *
 * Files are served through a model that they are attached to (see [[Attachments]]). For a `blobs:` URI the URL
 * names the model of the current object or the context model, or one of its imports if the file was attached
 * there. Other targets are returned as they are.
 */
class Files extends Rdf {
  override def dispatch: DispatchIt = {
    case method@"url" => super.dispatch(method)
  }

  override protected def methods(target: Any): PartialFunction[String, String] = {
    case "url" => target match {
      case ref: IReference if Attachments.keyOf(ref).isDefined =>
        val key = Attachments.keyOf(ref).get
        val model = (target match {
          case o: IObject => Option(o.getModel)
          case _ => Globals.contextModel.vend.toOption
        }).map(m => Attachments.accessibleThrough(m, ref).getOrElse(m))
        Files.url(key, model)
      case _ => String.valueOf(target)
    }
  }
}

object Files {
  /** The URL of the file with the given key in the model, relative to the server. */
  def url(key: String, model: Option[IModel]): String =
    S.contextPath + "/files/" + key + model.map(m => "?model=" + Helpers.urlEncode(m.getURI.toString)).getOrElse("")
}
