package filters

import com.typesafe.scalalogging.LazyLogging
import org.apache.pekko.stream.Materializer
import play.api.libs.json.Json
import play.api.mvc.{Filter, RequestHeader, Result}
import play.api.routing.Router

import java.util.concurrent.TimeoutException
import javax.inject.Inject
import scala.concurrent.{ExecutionContext, Future}
import scala.concurrent.duration._
import scala.util.{Failure, Success, Try}

class AccessLogFilter @Inject() (implicit val mat: Materializer, ec: ExecutionContext) extends Filter with LazyLogging {

  // Play generates $id<[^/]+> for a :id parameter in the routes file.
  private val parameter = """\$(\w+)<[^>]+>""".r

  private val numericSegment = """/[0-9]+(?=/|$)""".r

  override def apply(next: RequestHeader => Future[Result])(request: RequestHeader): Future[Result] = {
    val start = System.nanoTime()
    val route = request.attrs.get(Router.Attrs.HandlerDef)
      .map(handler => parameter.replaceAllIn(handler.path, ":$1"))
      .getOrElse(numericSegment.replaceAllIn(request.path, "/{id}"))

    Try(next(request)).fold(Future.failed, identity).transform { result =>
      val event = Json.obj(
        "method" -> request.method,
        "route" -> route,
        "status" -> result.toOption.map(_.header.status),
        "duration_ms" -> (System.nanoTime() - start).nanos.toMillis
      )
      val access = result match {
        case Success(_) => event
        case Failure(_: TimeoutException) => event ++ Json.obj("error" -> "timeout")
        case Failure(_) => event ++ Json.obj("error" -> "failed")
      }
      logger.info(s"HTTP_ACCESS ${Json.stringify(access)}")
      result
    }
  }
}
