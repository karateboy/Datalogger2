package models

import akka.actor.{ActorSystem, Props}
import org.mongodb.scala.result.UpdateResult
import org.scalatest.funsuite.AnyFunSuite
import play.api.libs.json.{JsNull, JsString, JsValue}
import play.api.libs.ws.{WSClient, WSRequest, WSResponse}

import java.lang.reflect.{InvocationHandler, Method, Proxy}
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.concurrent.duration._
import scala.concurrent.{Await, Future, Promise}

class InstrumentStatusTypeForwarderTest extends AnyFunSuite {
  test("syncs monitors independently when remote and local responses complete out of order") {
    withForwarder(Seq("monitor-a", "monitor-b")) { (actor, ws, db) =>
      actor ! ForwardManager.UpdateInstrumentStatusType

      val firstIdRequest = ws.nextRequest()
      val secondIdRequest = ws.nextRequest()
      assert(Set(firstIdRequest.url, secondIdRequest.url) == Set(
        "http://central/InstrumentStatusTypeIds/monitor-a",
        "http://central/InstrumentStatusTypeIds/monitor-b"
      ))

      secondIdRequest.respondJson(JsString("remote-b"))
      firstIdRequest.respondJson(JsString("remote-a"))
      val firstDbQuery = db.nextQuery()
      val secondDbQuery = db.nextQuery()
      secondDbQuery.success(Seq(instrument))
      firstDbQuery.success(Seq(instrument))

      val firstUpload = ws.nextRequest()
      val secondUpload = ws.nextRequest()
      assert(Set(firstUpload.url, secondUpload.url) == Set(
        "http://central/InstrumentStatusTypeMap/monitor-a",
        "http://central/InstrumentStatusTypeMap/monitor-b"
      ))
      actor ! ForwardManager.UpdateInstrumentStatusType
      secondUpload.respondStatus(200)
      firstUpload.respondStatus(200)

      val thirdDbQuery = db.nextQuery()
      val fourthDbQuery = db.nextQuery()
      fourthDbQuery.success(Seq(instrument))
      thirdDbQuery.success(Seq(instrument))

      assert(db.pollQuery(300) == null)
      assert(ws.pollRequest(300) == null)
    }
  }

  test("coalesces repeated updates received while a monitor sync is in progress") {
    withForwarder(Seq("monitor-a")) { (actor, ws, db) =>
      actor ! ForwardManager.UpdateInstrumentStatusType
      val idRequest = ws.nextRequest()
      (1 to 5).foreach(_ => actor ! ForwardManager.UpdateInstrumentStatusType)
      idRequest.respondJson(JsString("remote"))

      db.nextQuery().success(Seq.empty)
      db.nextQuery().success(Seq.empty)

      assert(db.pollQuery(300) == null)
      assert(ws.pollRequest(300) == null)
    }
  }

  test("retries a failed upload on the next update and caches only a successful upload") {
    withForwarder(Seq("monitor-a")) { (actor, ws, db) =>
      actor ! ForwardManager.UpdateInstrumentStatusType
      ws.nextRequest().respondJson(JsString("remote"))
      db.nextQuery().success(Seq(instrument))
      val failedUpload = ws.nextRequest()
      actor ! ForwardManager.UpdateInstrumentStatusType
      failedUpload.respondStatus(500)

      db.nextQuery().success(Seq(instrument))
      val successfulUpload = ws.nextRequest()
      actor ! ForwardManager.UpdateInstrumentStatusType
      successfulUpload.respondStatus(200)
      db.nextQuery().success(Seq(instrument))
      assert(ws.pollRequest(300) == null)
      assert(db.pollQuery(300) == null)
    }
  }

  private def withForwarder(monitors: Seq[String])(
    testBody: (akka.actor.ActorRef, ControlledWsClient, ControlledInstrumentDB) => Unit
  ): Unit = {
    val system = ActorSystem("InstrumentStatusTypeForwarderTest")
    val ws = new ControlledWsClient
    val db = new ControlledInstrumentDB
    val actor = system.actorOf(Props(new InstrumentStatusTypeForwarder(db, ws.client)("central", monitors)))
    try testBody(actor, ws, db)
    finally Await.result(system.terminate(), 5.seconds)
  }

  private val instrument = Instrument(
    "sensor-1",
    "test",
    Protocol.ProtocolParam("test", None, None, None),
    "",
    active = true,
    state = "",
    statusType = Some(List(InstrumentStatusType("temperature", 1, "Temperature", "C")))
  )

  private class ControlledInstrumentDB extends InstrumentDB {
    private val queries = new LinkedBlockingQueue[Promise[Seq[Instrument]]]()

    override def upsertInstrument(inst: Instrument): Boolean = false
    override def getInstrumentList(): Seq[Instrument] = Seq.empty
    override def getAllInstrumentFuture: Future[Seq[Instrument]] = {
      val query = Promise[Seq[Instrument]]()
      queries.offer(query)
      query.future
    }
    override def getInstrumentFuture(id: String): Future[Instrument] = Future.failed(new UnsupportedOperationException)
    override def delete(id: String): Boolean = false
    override def activate(id: String): Future[UpdateResult] = Future.failed(new UnsupportedOperationException)
    override def deactivate(id: String): Future[UpdateResult] = Future.failed(new UnsupportedOperationException)
    override def setState(id: String, state: String): Future[UpdateResult] = Future.failed(new UnsupportedOperationException)
    override def updateStatusType(id: String, statusList: List[InstrumentStatusType]): Future[UpdateResult] =
      Future.failed(new UnsupportedOperationException)
    override def getInstrument(id: String): Seq[Instrument] = Seq.empty

    def nextQuery(): Promise[Seq[Instrument]] = {
      val query = queries.poll(5, TimeUnit.SECONDS)
      assert(query != null, "timed out waiting for local instrument query")
      query
    }

    def pollQuery(timeoutMillis: Long): Promise[Seq[Instrument]] = queries.poll(timeoutMillis, TimeUnit.MILLISECONDS)
  }

  private class ControlledWsClient extends InvocationHandler {
    private val requests = new LinkedBlockingQueue[PendingRequest]()
    val client: WSClient = proxy[WSClient](this)

    override def invoke(proxyObject: Any, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
      case "url" => request(args(0).toString)
      case "close" => null
      case "toString" => "ControlledWsClient"
      case _ => null
    }

    private def request(url: String): WSRequest = proxy[WSRequest](new InvocationHandler {
      override def invoke(proxyObject: Any, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
        case "get" => enqueue("GET", url, None)
        case "put" => enqueue("PUT", url, Option(args(0).asInstanceOf[JsValue]))
        case "toString" => s"ControlledWSRequest($url)"
        case _ => null
      }
    })

    private def enqueue(method: String, url: String, body: Option[JsValue]): AnyRef = {
      val request = PendingRequest(method, url, body, Promise[WSResponse]())
      requests.offer(request)
      request.response.future.asInstanceOf[AnyRef]
    }

    def nextRequest(): PendingRequest = {
      val request = requests.poll(5, TimeUnit.SECONDS)
      assert(request != null, "timed out waiting for HTTP request")
      request
    }

    def pollRequest(timeoutMillis: Long): PendingRequest = requests.poll(timeoutMillis, TimeUnit.MILLISECONDS)

    private def proxy[T](handler: InvocationHandler)(implicit manifest: Manifest[T]): T =
      Proxy.newProxyInstance(manifest.runtimeClass.getClassLoader, Array(manifest.runtimeClass), handler).asInstanceOf[T]
  }

  private case class PendingRequest(method: String, url: String, body: Option[JsValue], response: Promise[WSResponse]) {
    def respondJson(value: JsValue): Unit = response.success(responseValue(200, value))
    def respondStatus(status: Int): Unit = response.success(responseValue(status, JsNull))

    private def responseValue(status: Int, json: JsValue): WSResponse =
      Proxy.newProxyInstance(classOf[WSResponse].getClassLoader, Array(classOf[WSResponse]), new InvocationHandler {
        override def invoke(proxyObject: Any, method: Method, args: Array[AnyRef]): AnyRef = method.getName match {
          case "status" => Int.box(status)
          case "json" => json
          case "toString" => s"ControlledWSResponse($status)"
          case _ => null
        }
      }).asInstanceOf[WSResponse]
  }
}