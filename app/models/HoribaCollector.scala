package models

import akka.actor.{Actor, ActorRef, Cancellable}
import akka.io.{IO, UdpConnected}
import akka.util.ByteString
import com.github.nscala_time.time.Imports.{DateTime, LocalTime}
import models.ModelHelper._
import models.MultiCalibrator.TriggerVault
import models.Protocol.ProtocolParam
import play.api._
import play.api.libs.json._

import javax.inject.Inject
import scala.collection.mutable

case class HoribaConfig(calibrationTime: Option[LocalTime],
                        raiseTime: Option[Int], downTime: Option[Int], holdTime: Option[Int],
                        calibrateZeoSeq: Option[String], calibrateSpanSeq: Option[String],
                        calibratorPurgeSeq: Option[String], calibratorPurgeTime: Option[Int],
                        calibrateZeoDO: Option[Int], calibrateSpanDO: Option[Int], skipInternalVault: Option[Boolean])

object HoribaCollector {
  private val FlameStatus = "FlameStatus"
  val Press = "Press"
  val Flow = "Flow"
  val Temp = "Temp"
  val InstrumentStatusTypeList: List[InstrumentStatusType] = List(
    InstrumentStatusType(FlameStatus, 10, "Flame Status", "0:Extinguishing/1:Ignition sequence/2:Ignition"),
    InstrumentStatusType(Press + 0, 37, "Pressure 0", "kPa"),
    InstrumentStatusType(Press + 1, 37, "Pressure 1", "kPa"),
    InstrumentStatusType(Press + 2, 37, "Pressure 2", "kPa"),
    InstrumentStatusType(Flow + 0, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 1, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 2, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 3, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 4, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 5, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 6, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 7, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 8, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Flow + 9, 38, "Flow 0", "L/min"),
    InstrumentStatusType(Temp + 0, 39, "Temperature 0", "C"),
    InstrumentStatusType(Temp + 1, 39, "Temperature 1", "C"),
    InstrumentStatusType(Temp + 2, 39, "Temperature 2", "C"),
    InstrumentStatusType(Temp + 3, 39, "Temperature 3", "C"),
    InstrumentStatusType(Temp + 4, 39, "Temperature 4", "C"),
    InstrumentStatusType(Temp + 5, 39, "Temperature 5", "C"),
    InstrumentStatusType(Temp + 6, 39, "Temperature 6", "C"),
    InstrumentStatusType(Temp + 7, 39, "Temperature 7", "C"),
    InstrumentStatusType(Temp + 8, 39, "Temperature 8", "C"),
    InstrumentStatusType(Temp + 9, 39, "Temperature 9", "C"))

  implicit val cfgRead: Reads[HoribaConfig] = Json.reads[HoribaConfig]
  implicit val cfgWrite: OWrites[HoribaConfig] = Json.writes[HoribaConfig]

  private case object ReadData

  private case object CheckStatus

}

abstract class HoribaCollector @Inject()
(instrumentOp: InstrumentDB, instrumentStatusOp: InstrumentStatusDB,
 calibrationOp: CalibrationDB, monitorTypeOp: MonitorTypeDB)
(id: String,
 protocol: ProtocolParam,
 config: HoribaConfig,
 name: String,
 mtList: List[String],
 RECEIVE_ID: Byte,
 logger: Logger) extends Actor {

  import DataCollectManager._
  import HoribaCollector._
  import TapiTxx._
  import context.dispatcher
  import models.TapiTxxCollector._

  import scala.concurrent.duration._
  import scala.concurrent.{Future, blocking}

  logger.info(s"HoribaCollector ($name) created $id:$protocol $config")
  val timer: Cancellable = context.system.scheduler.scheduleAtFixedRate(FiniteDuration(1, SECONDS), Duration(2, SECONDS), self, ReadData)
  private val statusTimer = context.system.scheduler.scheduleAtFixedRate(FiniteDuration(30, SECONDS), Duration(1, MINUTES), self, CheckStatus)

  @volatile var (collectorState, instrumentStatusTypesOpt) = {
    val instrument = instrumentOp.getInstrument(id)
    val inst = instrument.head
    (inst.state, inst.statusType)
  }

  if (instrumentStatusTypesOpt.isEmpty) {
    instrumentStatusTypesOpt = Some(InstrumentStatusTypeList)
    instrumentOp.updateStatusType(id, InstrumentStatusTypeList)
  } else {
    val instrumentStatusTypes = instrumentStatusTypesOpt.get
    if (instrumentStatusTypes.length != InstrumentStatusTypeList.length) {
      instrumentOp.updateStatusType(id, InstrumentStatusTypeList)
    }
  }

  @volatile var nextLoggingStatusTime: DateTime = getNextTime(30)
  @volatile var statusMap = Map.empty[String, Double]
  @volatile var raiseStartTimerOpt: Option[Cancellable] = None
  @volatile var calibrateTimerOpt: Option[Cancellable] = None

  def logStatus(): Unit = {
    import com.github.nscala_time.time.Imports._
    //Log Instrument state
    if (DateTime.now() > nextLoggingStatusTime) {
      try {
        val statusList = statusMap map { kv => InstrumentStatusDB.Status(kv._1, kv._2) }
        val is = InstrumentStatusDB.InstrumentStatus(DateTime.now().toDate, id, statusList.toList)
        instrumentStatusOp.log(is)
      } catch {
        case _: Throwable =>
          logger.error("Log instrument status failed")
      }
      nextLoggingStatusTime = getNextTime(30)
    }
  }

  // override postRestart so we don't call preStart and schedule a new message
  override def postRestart(reason: Throwable): Unit = {}

  private def processResponse(data: ByteString)(implicit calibrateRecordStart: Boolean): Unit = {
    def getResponse: (String, String) = {
      assert(data(0) == 0x1)
      assert(data(data.length - 1) == 0x3)

      val cmd = data.slice(7, 11).decodeString("US-ASCII")
      val prmStr = data.slice(12, data.length - 3).decodeString("US-ASCII")
      (cmd, prmStr)
    }

    val (cmd, prmStr) = getResponse
    cmd match {
      case "R001" =>
        val result = prmStr.split(",")

        val mtd = mtList.zipWithIndex.map {
          pair => {
            val (mt, idx) = pair
            val value = result(2 + idx).substring(5).toDouble
            MonitorTypeData(mt, value, collectorState)
          }
        }

        if (calibrateRecordStart)
          self ! ReportData(mtd)

        context.parent ! ReportData(mtd)

      case "A024" =>
        logger.info(s"Response from line change (A024)")
        logger.info(prmStr)

      case "A029" =>
        logger.info(s" Response from user zero (A029)")
        logger.info(prmStr)

      case "A030" =>
        logger.info(s" Response from user span (A030)")
        logger.info(prmStr)

      case "R010" =>
        val result = prmStr.split(",")
        if (result.length >= 2) {
          val value = result(1).toDouble
          statusMap += (FlameStatus -> value)
        }

      case "R037" =>
        val ret = prmStr.split(",")
        if (ret.length == 31 && ret(0) == "00") {
          for (idx <- 0 to 2) {
            val cc = ret(1 + idx * 3)
            val dp = ret(1 + idx * 3 + 1)
            val value = ret(1 + idx * 3 + 2).toDouble
            statusMap += (Press + idx -> value)
          }
        }

      case "R038" =>
      //logger.info("R038")
      //logger.info(prmStr)
      //val ret = prmStr.split(",")
      //logger.info("#=" + ret.length)
    }
  }

  def receive: Receive = {
    case UdpConnected.Connected =>
      logger.debug(s"UDP connected...")
      context become connectionReady(sender())(calibrateRecordStart = false)

    case UdpConnected.Disconnected =>
      context.stop(self)
  }

  private def reqData(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'R', '0', '0', '1', 0x2)
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  import context.system

  import java.net._

  if (protocol.protocol == Protocol.serial)
    context.actorOf(HoribaSerialConnection.props(protocol))
  else
    IO(UdpConnected) ! UdpConnected.Connect(self, new InetSocketAddress(protocol.host.get, 53700))

  private def reqFlameStatus(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'R', '0', '1', '0', 0x2)
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqPressure(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'R', '0', '3', '7', 0x2)
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqFlow(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'R', '0', '3', '8', 0x2)
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqZeroCalibration(connection: ActorRef): Unit = {
    reqZero(connection)

    //    val componentNo = if (mt == mtCH4)
    //      '0'.toByte
    //    else if (mt == mtTHC)
    //      '2'.toByte
    //    else {
    //      throw new Exception(s"Invalid monitorType ${mt.toString}")
    //    }
    //
    //    val reqCmd = Array[Byte](0x1, '0', '2', '0', '2', '0', '0',
    //      'A', '0', '2', '9', 0x2, componentNo)
    //    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    //    val fcsStr = "%x".format(FCS.toByte)
    //    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    //    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqSpanCalibration(connection: ActorRef): Unit = {
    reqSpan(connection)

    //    val componentNo = if (mt == mtCH4)
    //      '0'.toByte
    //    else if (mt == mtTHC)
    //      '2'.toByte
    //    else {
    //      throw new Exception(s"Invalid monitorType ${mt.toString}")
    //    }
    //
    //    val reqCmd = Array[Byte](0x1, '0', '2', '0', '2', '0', '0',
    //      'A', '0', '3', '0', 0x2, componentNo)
    //    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    //    val fcsStr = "%x".format(FCS.toByte)
    //    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    //    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqNormal(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'A', '0', '2', '4', 0x2, '0')
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqZero(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'A', '0', '2', '4', 0x2, '1')
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def reqSpan(connection: ActorRef): Unit = {
    val reqCmd = Array[Byte](0x1, '0', RECEIVE_ID, '0', RECEIVE_ID, '0', '0',
      'A', '0', '2', '4', 0x2, '2')
    val FCS = reqCmd.foldLeft(0x0)((a, b) => a ^ b.toByte)
    val fcsStr = "%x".format(FCS.toByte)
    val reqFrame = reqCmd ++ (fcsStr.getBytes("UTF-8")).:+(0x3.toByte)
    connection ! UdpConnected.Send(ByteString(reqFrame))
  }

  private def setupSpanRaiseStartTimer(connection: ActorRef): Unit = {
    raiseStartTimerOpt =
      if (config.calibratorPurgeTime.isDefined && config.calibratorPurgeTime.get != 0) {
        collectorState = MonitorStatus.NormalStat
        reqNormal(connection)
        instrumentOp.setState(id, collectorState)

        Some(purgeCalibrator())
      } else
        Some(system.scheduler.scheduleOnce(Duration(1, SECONDS), self, RaiseStart))
  }

  private def purgeCalibrator(): Cancellable = {
    import scala.concurrent.duration._
    def triggerCalibratorPurge(v: Boolean): Unit = {
      try {
        if (v && config.calibratorPurgeSeq.isDefined)
          context.parent ! ExecuteSeq(config.calibratorPurgeSeq.get, v)
        else
          context.parent ! ExecuteSeq(T700_STANDBY_SEQ, on = true)
      } catch {
        case ex: Exception =>
          ModelHelper.logException(ex)
      }
    }

    val purgeTime = config.calibratorPurgeTime.get
    logger.info(s"Purge calibrator. Delay start of calibration $purgeTime seconds")
    triggerCalibratorPurge(true)
    system.scheduler.scheduleOnce(Duration(purgeTime + 1, SECONDS), self, RaiseStart)
  }

  private def connectionReady(connection: ActorRef)(implicit calibrateRecordStart: Boolean): Receive = {

    case UdpConnected.Received(data) =>
      processResponse(data)

    case UdpConnected.Disconnect =>
      connection ! UdpConnected.Disconnect

    case UdpConnected.Disconnected => context.stop(self)

    case ReadData =>
      reqData(connection)
      logStatus()

    case CheckStatus =>
      reqFlameStatus(connection)
      reqPressure(connection)
      reqFlow(connection)

    case SetState(id, state) =>
      Future {
        blocking {
          collectorState = state
          instrumentOp.setState(id, state)
          if (state == MonitorStatus.NormalStat) {
            reqNormal(connection)
            raiseStartTimerOpt map {
              timer => timer.cancel()
            }
          }
        }
      }

    case AutoCalibration(instId) =>
      assert(instId == id)
      collectorState = MonitorStatus.ZeroCalibrationStat
      instrumentOp.setState(id, collectorState)
      context become calibrationHandler(connection, AutoZero,
        com.github.nscala_time.time.Imports.DateTime.now, recording = false, List.empty[MonitorTypeData],
        Map.empty[String, Option[Double]])
      self ! RaiseStart

    case ManualZeroCalibration(instId) =>
      assert(instId == id)
      collectorState = MonitorStatus.ZeroCalibrationStat
      instrumentOp.setState(id, collectorState)
      context become calibrationHandler(connection, ManualZero,
        com.github.nscala_time.time.Imports.DateTime.now, recording = false, List.empty[MonitorTypeData],
        Map.empty[String, Option[Double]])
      self ! RaiseStart

    case ManualSpanCalibration(instId) =>
      assert(instId == id)
      context become calibrationHandler(connection, ManualSpan,
        com.github.nscala_time.time.Imports.DateTime.now, recording = false, List.empty[MonitorTypeData],
        Map.empty[String, Option[Double]])

      setupSpanRaiseStartTimer(connection)

    case TriggerVault(zero, value) =>
      if (value) {
        if (zero)
          reqZeroCalibration(connection)
        else
          reqSpanCalibration(connection)
      } else
        reqNormal(connection)

  }

  private def calibrationHandler(connection: ActorRef, calibrationType: CalibrationType,
                                 startTime: com.github.nscala_time.time.Imports.DateTime,
                                 recording: Boolean,
                                 calibrationDataList: List[MonitorTypeData],
                                 zeroMap: Map[String, Option[Double]]): Receive = {

    case UdpConnected.Received(data) =>
      processResponse(data)(recording)

    case UdpConnected.Disconnect =>
      connection ! UdpConnected.Disconnect

    case UdpConnected.Disconnected => context.stop(self)

    case ReadData =>
      reqData(connection)
      logStatus()

    case RaiseStart =>
      Future {
        blocking {
          if (calibrationType.zero)
            collectorState = MonitorStatus.ZeroCalibrationStat
          else
            collectorState = MonitorStatus.SpanCalibrationStat

          instrumentOp.setState(id, collectorState)

          logger.info(s"$calibrationType RaiseStart")

          if (calibrationType.zero) {
            for (seqNo <- config.calibrateZeoSeq)
              context.parent ! ExecuteSeq(seqNo, on = true)

            if (!config.skipInternalVault.getOrElse(false))
              reqZeroCalibration(connection)
          } else {
            for (seqNo <- config.calibrateSpanSeq)
              context.parent ! ExecuteSeq(seqNo, on = true)

            if (!config.skipInternalVault.getOrElse(false))
              reqSpanCalibration(connection)
          }
          for (raiseTime <- config.raiseTime)
            calibrateTimerOpt = Some(context.system.scheduler.scheduleOnce(Duration(raiseTime, SECONDS), self, HoldStart))
        }
      }

    case reportData: ReportData =>
      if (recording) {
        val data = reportData.dataList(monitorTypeOp, id.endsWith("_TEST"))
        context become calibrationHandler(connection, calibrationType, startTime, recording,
          data ::: calibrationDataList, zeroMap)
      }

    case HoldStart =>
      logger.debug(s"$calibrationType HoldStart")
      context become calibrationHandler(connection, calibrationType, startTime, recording = true,
        calibrationDataList, zeroMap)
      for (holdTime <- config.holdTime)
        calibrateTimerOpt = Some(system.scheduler.scheduleOnce(Duration(holdTime, SECONDS), self, DownStart))

    case DownStart =>
      logger.debug(s"$calibrationType DownStart")
      context become calibrationHandler(connection, calibrationType, startTime, recording = false,
        calibrationDataList, zeroMap)

      context.parent ! ExecuteSeq(T700_STANDBY_SEQ, on = true)

      calibrateTimerOpt = if (calibrationType.auto && calibrationType.zero) {
        self ! CalibrateEnd
        None
      } else {
        collectorState = MonitorStatus.CalibrationResume
        instrumentOp.setState(id, collectorState)
        for (downTime <- config.downTime) yield
          system.scheduler.scheduleOnce(Duration(downTime, SECONDS), self, CalibrateEnd)
      }

      reqNormal(connection)

    case CalibrateEnd =>
      val mtValueMap = mutable.Map.empty[String, List[Double]]
      for {
        record <- calibrationDataList
      } {
        val dataList = mtValueMap.getOrElseUpdate(record.mt, List.empty[Double])
        mtValueMap.put(record.mt, record.value :: dataList)
      }

      val mtAvgMap = mtValueMap map {
        mt_values =>
          val mt = mt_values._1
          val values = mt_values._2
          val avg = if (values.isEmpty)
            None
          else
            Some(values.sum / values.length)
          mt -> avg
      }

      if (calibrationType.auto && calibrationType.zero) {
        logger.info(s"zero calibration end.")
        context become calibrationHandler(connection, AutoSpan, startTime, recording = false, List.empty[MonitorTypeData], mtAvgMap.toMap)

        setupSpanRaiseStartTimer(connection)
      } else {
        logger.info(s"calibration end.")
        val monitorTypes = mtAvgMap.keySet.toList
        val calibrationList =
          if (calibrationType.auto) {
            for {
              mt <- monitorTypes
              zeroValue = zeroMap(mt)
              avg = mtAvgMap(mt)
            } yield Calibration(Some(Monitor.activeId), mt, startTime.toDate, com.github.nscala_time.time.Imports.DateTime.now.toDate, zeroValue, monitorTypeOp.map(mt).span, avg)
          } else {
            for {
              mt <- monitorTypes
              avg = mtAvgMap(mt)
            } yield {
              if (calibrationType.zero) {
                Calibration(Some(Monitor.activeId), mt, startTime.toDate, com.github.nscala_time.time.Imports.DateTime.now.toDate, avg, None, None)
              } else {
                Calibration(Some(Monitor.activeId), mt, startTime.toDate, com.github.nscala_time.time.Imports.DateTime.now.toDate, None, monitorTypeOp.map(mt).span, avg)
              }
            }
          }
        for (cal <- calibrationList) {
          cal.updateStatus(monitorTypeOp.map(cal.monitorType))
          calibrationOp.insertFuture(cal)
        }

        self ! SetState(id, MonitorStatus.NormalStat)
      }

    case CheckStatus =>
      reqFlameStatus(connection)
      reqPressure(connection)
      reqFlow(connection)

    case SetState(id, state) =>
      Future {
        blocking {
          if (state == MonitorStatus.NormalStat) {
            collectorState = state
            instrumentOp.setState(id, state)

            reqNormal(connection)
            calibrateTimerOpt map {
              timer => timer.cancel()
            }
            context.parent ! ExecuteSeq(T700_STANDBY_SEQ, on = true)
            context become connectionReady(connection)(calibrateRecordStart = false)
          } else {
            logger.info(s"Ignore setState $state during calibration")
          }
        }
      }
  }

  override def postStop(): Unit = {
    timer.cancel()
    statusTimer.cancel()
  }
}
