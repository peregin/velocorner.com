package filters

import ch.qos.logback.classic.{Logger, spi}
import ch.qos.logback.core.read.ListAppender
import org.apache.pekko.stream.Materializer
import org.mockito.Mockito.mock
import org.scalatestplus.play.PlaySpec
import org.slf4j.LoggerFactory
import play.api.libs.json.{JsNull, Json}
import play.api.mvc.{Result, Results}
import play.api.routing.{HandlerDef, Router}
import play.api.test.FakeRequest

import java.util.concurrent.TimeoutException
import scala.concurrent.duration._
import scala.concurrent.{Await, ExecutionContext, Future, Promise}

class AccessLogFilterSpec extends PlaySpec {
  private val filter = new AccessLogFilter()(using mock(classOf[Materializer]), ExecutionContext.parasitic)
  private val request = FakeRequest("GET", "/api/activities/123/route?token=secret").withHeaders("Authorization" -> "Bearer secret")

  private def accessEvent(run: ListAppender[spi.ILoggingEvent] => Unit) = {
    val logger = LoggerFactory.getLogger(classOf[AccessLogFilter]).asInstanceOf[Logger]
    val appender = new ListAppender[spi.ILoggingEvent]()
    appender.start()
    logger.addAppender(appender)
    try {
      run(appender)
      appender.list.size() mustBe 1
      val message = appender.list.get(0).getFormattedMessage
      message must startWith("HTTP_ACCESS ")
      val event = Json.parse(message.stripPrefix("HTTP_ACCESS "))
      (event \ "duration_ms").as[Long] must be >= 0L
      event
    } finally {
      logger.detachAppender(appender)
      appender.stop()
    }
  }

  "AccessLogFilter" should {
    "log the route template and returned status once the action completes" in {
      val handler = HandlerDef(
        getClass.getClassLoader,
        "router",
        "ActivityController",
        "route",
        Seq(classOf[Long]),
        "GET",
        "/api/activities/$id<[^/]+>/route"
      )
      val routed = request.addAttr(Router.Attrs.HandlerDef, handler)
      val pending = Promise[Result]()
      val event = accessEvent { logs =>
        val response = filter(_ => pending.future)(routed)
        logs.list.isEmpty mustBe true
        pending.success(Results.NotFound)
        Await.result(response, 5.seconds).header.status mustBe 404
      }
      (event \ "method").as[String] mustBe "GET"
      (event \ "route").as[String] mustBe "/api/activities/:id/route"
      (event \ "status").as[Int] mustBe 404
      event.toString must not include "secret"
    }

    "log the request path for unmatched routes without the query string" in {
      val unmatched = FakeRequest("GET", "/api/v2/missing/12/34?token=secret")
      val event = accessEvent { _ =>
        Await.result(filter(_ => Future.successful(Results.NotFound))(unmatched), 5.seconds)
      }
      (event \ "route").as[String] mustBe "/api/v2/missing/{id}/{id}"
    }

    "record a timeout without exposing request data or changing the failure" in {
      val timeout = new TimeoutException("secret")
      val event = accessEvent { _ =>
        val response = filter(_ => Future.failed(timeout))(request)
        intercept[TimeoutException](Await.result(response, 5.seconds)) mustBe timeout
      }
      (event \ "route").as[String] mustBe "/api/activities/{id}/route"
      (event \ "status").get mustBe JsNull
      (event \ "error").as[String] mustBe "timeout"
      event.toString must not include "secret"
    }

    "preserve synchronous failures for Play to handle" in {
      val error = new IllegalStateException("secret")
      val event = accessEvent { _ =>
        val response = filter(_ => throw error)(request)
        intercept[IllegalStateException](Await.result(response, 5.seconds)) mustBe error
      }
      (event \ "error").as[String] mustBe "failed"
      (event \ "status").get mustBe JsNull
      event.toString must not include "secret"
    }
  }
}
