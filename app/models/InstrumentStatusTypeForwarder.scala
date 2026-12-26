package models

import akka.actor.Actor
import com.google.inject.assistedinject.Assisted
import play.api.Logger
import play.api.libs.json.{JsError, Json, OWrites}
import play.api.libs.ws.{WSClient, WSResponse}

import javax.inject._
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.util.{Failure, Success, Try}

case class InstrumentStatusTypeMap(instrumentId: String, statusTypeSeq: Seq[InstrumentStatusType])

object InstrumentStatusTypeForwarder {
  trait Factory {
    def apply(@Assisted("server") server: String, @Assisted("monitors") monitors: Seq[String]): Actor
  }

  private case class RemoteIdsFetched(monitor: String, result: Try[String])
  private case class LocalInstrumentsFetched(monitor: String, result: Try[Seq[Instrument]])
  private case class StatusTypesUploaded(monitor: String, ids: String, result: Try[Unit])

  private case class MonitorSyncState(remoteIds: Option[String] = None,
                                      inProgress: Boolean = false,
                                      pending: Boolean = false)
}

class InstrumentStatusTypeForwarder @Inject()(instrumentOp: InstrumentDB, ws: WSClient)
  (@Assisted("server") server: String, @Assisted("monitors") monitors: Seq[String]) extends Actor {
  val logger: Logger = Logger(this.getClass)
  import ForwardManager._
  import InstrumentStatusTypeForwarder._

  private var monitorStates: Map[String, MonitorSyncState] = monitors.distinct.map(_ -> MonitorSyncState()).toMap

  logger.info(s"InstrumentStatusTypeForwarder started server=$server monitor=${monitors.mkString(",")}")

  def receive: Receive = {
    case UpdateInstrumentStatusType =>
      monitors.distinct.foreach(requestSync)
    case RemoteIdsFetched(monitor, result) =>
      result match {
        case Success(ids) =>
          monitorStates += monitor -> monitorStates(monitor).copy(remoteIds = Some(ids))
          fetchStatusTypes(monitor)
        case Failure(ex) =>
          logFailure(monitor, ex)
          finishSync(monitor)
      }
    case LocalInstrumentsFetched(monitor, result) =>
      result match {
        case Success(records) =>
          val withStatusType = records.filter(_.statusType.isDefined)
          if (withStatusType.isEmpty) {
            finishSync(monitor)
          } else {
            val myIds = withStatusType.map { inst =>
              inst._id + inst.statusType.get.mkString("")
            }.mkString("")

            if (myIds == monitorStates(monitor).remoteIds.get) {
              finishSync(monitor)
            } else {
              logger.info("statusTypeId is not equal. updating...")
              val istMaps = withStatusType.map { inst =>
                InstrumentStatusTypeMap(inst._id, inst.statusType.get)
              }
              implicit val write1: OWrites[InstrumentStatusType] = Json.writes[InstrumentStatusType]
              implicit val writer: OWrites[InstrumentStatusTypeMap] = Json.writes[InstrumentStatusTypeMap]
              val url = s"http://$server/InstrumentStatusTypeMap/$monitor"
              watch(ws.url(url).put(Json.toJson(istMaps)).map { response =>
                requireSuccess(response, "PUT", url)
                myIds
              })(result => StatusTypesUploaded(monitor, myIds, result.map(_ => ())))
            }
          }
        case Failure(ex) =>
          logFailure(monitor, ex)
          finishSync(monitor)
      }
    case StatusTypesUploaded(monitor, ids, result) =>
      result match {
        case Success(_) => finishSync(monitor, Some(ids))
        case Failure(ex) =>
          logFailure(monitor, ex)
          finishSync(monitor)
      }
  }

  private def requestSync(monitor: String): Unit = {
    val state = monitorStates(monitor)
    if (state.inProgress) {
      monitorStates += monitor -> state.copy(pending = true)
    } else {
      monitorStates += monitor -> state.copy(inProgress = true, pending = false)
      if (state.remoteIds.isDefined)
        fetchStatusTypes(monitor)
      else
        fetchRemoteIds(monitor)
    }
  }

  private def fetchRemoteIds(monitor: String): Unit = {
    val url = s"http://$server/InstrumentStatusTypeIds/$monitor"
    watch(ws.url(url).get().map { response =>
      requireSuccess(response, "GET", url)
      response.json.validate[String].fold(
        error => throw new IllegalArgumentException(JsError.toJson(error).toString()),
        identity
      )
    })(result => RemoteIdsFetched(monitor, result))
  }

  private def fetchStatusTypes(monitor: String): Unit = {
    watch(instrumentOp.getAllInstrumentFuture)(result => LocalInstrumentsFetched(monitor, result))
  }

  private def finishSync(monitor: String, updatedIds: Option[String] = None): Unit = {
    val state = monitorStates(monitor)
    val completed = state.copy(remoteIds = updatedIds.orElse(state.remoteIds), inProgress = false, pending = false)
    monitorStates += monitor -> completed
    if (state.pending)
      requestSync(monitor)
  }

  private def watch[T](future: => Future[T])(toMessage: Try[T] => Any): Unit = {
    Try(future) match {
      case Success(result) => result.onComplete(value => self ! toMessage(value))
      case Failure(ex) => self ! toMessage(Failure(ex))
    }
  }

  private def requireSuccess(response: WSResponse, method: String, url: String): Unit = {
    if (response.status < 200 || response.status >= 300)
      throw new RuntimeException(s"$method $url failed with HTTP ${response.status}")
  }

  private def logFailure(monitor: String, ex: Throwable): Unit = {
    logger.error(s"InstrumentStatusTypeForwarder sync failed for monitor=$monitor", ex)
  }
}