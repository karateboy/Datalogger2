package models

import akka.actor.{Actor, Cancellable, Props}
import akka.io.UdpConnected
import akka.util.ByteString
import models.Protocol.ProtocolParam
import play.api.Logger

import scala.concurrent.duration._

private[models] trait HoribaSerialPort {
  def read(): Array[Byte]
  def write(data: Array[Byte]): Unit
  def close(): Unit
}

object HoribaSerialConnection {
  private[models] case object ReadSerial

  private val MaxFrameLength = 4096

  private[models] type PortFactory = (Int, Int) => HoribaSerialPort

  private[models] def props(protocol: ProtocolParam,
                            portFactory: PortFactory = openSerialPort _): Props =
    Props(new HoribaSerialConnection(protocol, portFactory))

  private def openSerialPort(portNumber: Int, baudRate: Int): HoribaSerialPort = {
    val comm = SerialComm.open(portNumber, baudRate)
    new HoribaSerialPort {
      override def read(): Array[Byte] = comm.readPort
      override def write(data: Array[Byte]): Unit = comm.os.write(data)
      override def close(): Unit = SerialComm.close(comm)
    }
  }

  private[models] def extractFrames(data: ByteString): (ByteString, List[ByteString]) = {
    var remaining = data
    val frames = List.newBuilder[ByteString]
    var searching = true

    while (searching && remaining.nonEmpty) {
      val start = remaining.indexOf(0x01.toByte)
      if (start < 0) {
        remaining = ByteString.empty
        searching = false
      } else if (start > 0) {
        remaining = remaining.drop(start)
      } else {
        val end = remaining.indexOf(0x03.toByte, 1)
        if (end >= 0 && end + 1 <= MaxFrameLength) {
          frames += remaining.take(end + 1)
          remaining = remaining.drop(end + 1)
        } else if (end >= 0 || remaining.length > MaxFrameLength) {
          val nextStart = remaining.indexOf(0x01.toByte, 1)
          if (nextStart >= 0)
            remaining = remaining.drop(nextStart)
          else {
            remaining = ByteString.empty
            searching = false
          }
        } else {
          searching = false
        }
      }
    }

    (remaining, frames.result())
  }
}

private[models] class HoribaSerialConnection(protocol: ProtocolParam,
                                             portFactory: HoribaSerialConnection.PortFactory) extends Actor {
  import HoribaSerialConnection._
  import context.dispatcher

  private val logger = Logger(getClass)
  private var port: Option[HoribaSerialPort] = None
  private var pollTimer: Option[Cancellable] = None
  private var responseBuffer = ByteString.empty
  private var disconnected = false

  override def preStart(): Unit = {
    try {
      port = Some(portFactory(protocol.comPort.get, protocol.speed.getOrElse(9600)))
      pollTimer = Some(context.system.scheduler.scheduleAtFixedRate(20.milliseconds, 20.milliseconds, self, ReadSerial))
      context.parent ! UdpConnected.Connected
    } catch {
      case ex: Throwable =>
        logger.error(s"Unable to open HORIBA serial connection: ${ex.getMessage}", ex)
        disconnect()
    }
  }

  override def postStop(): Unit = {
    pollTimer.foreach(_.cancel())
    port.foreach { serialPort =>
      try serialPort.close()
      catch {
        case ex: Throwable => logger.error(s"Unable to close HORIBA serial connection: ${ex.getMessage}", ex)
      }
    }
    port = None
  }

  override def receive: Receive = {
    case UdpConnected.Send(data, _) =>
      try port.foreach(_.write(data.toArray))
      catch {
        case ex: Throwable =>
          logger.error(s"HORIBA serial write failed: ${ex.getMessage}", ex)
          disconnect()
      }

    case ReadSerial =>
      try {
        port.foreach { serialPort =>
          val bytes = serialPort.read()
          if (bytes != null && bytes.nonEmpty) {
            val (remaining, frames) = extractFrames(responseBuffer ++ ByteString(bytes))
            responseBuffer = remaining
            frames.foreach(frame => context.parent ! UdpConnected.Received(frame))
          }
        }
      } catch {
        case ex: Throwable =>
          logger.error(s"HORIBA serial read failed: ${ex.getMessage}", ex)
          disconnect()
      }

    case UdpConnected.Disconnect => disconnect()
  }

  private def disconnect(): Unit = {
    if (!disconnected) {
      disconnected = true
      context.parent ! UdpConnected.Disconnected
    }
    context.stop(self)
  }
}