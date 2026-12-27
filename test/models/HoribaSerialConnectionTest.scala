package models

import akka.actor.{Actor, ActorRef, ActorSystem, Props}
import akka.io.UdpConnected
import akka.util.ByteString
import org.scalatest.funsuite.AnyFunSuite

import java.util.concurrent.{CountDownLatch, LinkedBlockingQueue, TimeUnit}
import scala.concurrent.Await
import scala.concurrent.duration._

class HoribaSerialConnectionTest extends AnyFunSuite {
  test("HORIBA drivers expose RS232 alongside their existing protocol") {
    val drivers = List(
      Horiba370Collector,
      HoribaApmaCollector,
      HoribaApnaCollector,
      HoribaApoaCollector,
      HoribaApsaCollector
    )

    drivers.foreach { driver =>
      assert(driver.protocol.contains(Protocol.serial), s"${driver.id} should support RS232")
      assert(driver.protocol.contains(Protocol.tcp), s"${driver.id} should retain its existing protocol")
    }
  }

  test("extracts complete SOH/ETX frames from fragmented input, noise, and multiple responses") {
    val firstFrame = ByteString(Array[Byte](0x01, 'A'.toByte, 'B'.toByte, 0x03))
    val secondFrame = ByteString(Array[Byte](0x01, 'C'.toByte, 0x03))

    val (partial, noFrames) = HoribaSerialConnection.extractFrames(ByteString(Array[Byte](0x01, 'A'.toByte)))
    assert(noFrames.isEmpty)
    assert(partial == ByteString(Array[Byte](0x01, 'A'.toByte)))

    val (completed, oneFrame) = HoribaSerialConnection.extractFrames(partial ++ ByteString(Array[Byte]('B'.toByte, 0x03)))
    assert(completed.isEmpty)
    assert(oneFrame == List(firstFrame))

    val input = ByteString("noise".getBytes("US-ASCII")) ++ firstFrame ++ secondFrame
    val (remaining, frames) = HoribaSerialConnection.extractFrames(input)
    assert(remaining.isEmpty)
    assert(frames == List(firstFrame, secondFrame))

    val oversized = ByteString(Array[Byte](0x01)) ++ ByteString(Array.fill[Byte](4097)('x'.toByte)) ++ secondFrame
    val (afterOversized, recoveredFrames) = HoribaSerialConnection.extractFrames(oversized)
    assert(afterOversized.isEmpty)
    assert(recoveredFrames == List(secondFrame))
  }

  test("serial actor writes the original command, forwards responses, and closes its port") {
    val serialPort = new FakeSerialPort
    withConnection(
      Protocol.ProtocolParam(Protocol.serial, None, Some(4), Some(19200)),
      (port, baud) => {
        serialPort.opened.offer((port, baud))
        serialPort
      }
    ) { (connection, events) =>
      assert(serialPort.opened.poll(5, TimeUnit.SECONDS) == ((4, 19200)))

      val command = Array[Byte](0x01, '0'.toByte, '2'.toByte, 0x02, 0x03)
      connection ! UdpConnected.Send(ByteString(command))
      assert(serialPort.writes.poll(5, TimeUnit.SECONDS).toList == command.toList)

      val firstFrame = Array[Byte](0x01, 'R'.toByte, '0'.toByte, 0x03)
      val secondFrame = Array[Byte](0x01, 'A'.toByte, '1'.toByte, 0x03)
      serialPort.incoming.offer("noise".getBytes("US-ASCII") ++ firstFrame.take(2))
      assert(events.poll(100, TimeUnit.MILLISECONDS) == null)

      serialPort.incoming.offer(firstFrame.drop(2) ++ secondFrame ++ "tail".getBytes("US-ASCII"))
      assert(nextEvent(events)._2 == UdpConnected.Received(ByteString(firstFrame)))
      assert(nextEvent(events)._2 == UdpConnected.Received(ByteString(secondFrame)))

      connection ! UdpConnected.Disconnect
      assert(nextEvent(events)._2 == UdpConnected.Disconnected)
      assert(serialPort.closed.await(5, TimeUnit.SECONDS))
    }
  }

  test("serial actor defaults to 9600 baud") {
    val serialPort = new FakeSerialPort
    withConnection(
      Protocol.ProtocolParam(Protocol.serial, None, Some(2), None),
      (port, baud) => {
        serialPort.opened.offer((port, baud))
        serialPort
      }
    ) { (connection, events) =>
      assert(serialPort.opened.poll(5, TimeUnit.SECONDS) == ((2, 9600)))
      connection ! UdpConnected.Disconnect
      assert(nextEvent(events)._2 == UdpConnected.Disconnected)
      assert(serialPort.closed.await(5, TimeUnit.SECONDS))
    }
  }

  test("serial connection failure notifies its parent") {
    val events = new LinkedBlockingQueue[Event]()
    val system = ActorSystem("HoribaSerialConnectionFailureTest")
    system.actorOf(Props(new ConnectionParent(
      Protocol.ProtocolParam(Protocol.serial, None, Some(1), None),
      (_, _) => throw new RuntimeException("port unavailable"),
      events
    )))

    try assert(nextEvent(events)._2 == UdpConnected.Disconnected)
    finally Await.result(system.terminate(), 5.seconds)
  }

  private type Event = (ActorRef, Any)

  private def withConnection(protocol: Protocol.ProtocolParam,
                             portFactory: HoribaSerialConnection.PortFactory)
                            (testBody: (ActorRef, LinkedBlockingQueue[Event]) => Unit): Unit = {
    val events = new LinkedBlockingQueue[Event]()
    val system = ActorSystem("HoribaSerialConnectionTest")
    system.actorOf(Props(new ConnectionParent(protocol, portFactory, events)))

    try {
      val (connection, message) = nextEvent(events)
      assert(message == UdpConnected.Connected)
      testBody(connection, events)
    } finally Await.result(system.terminate(), 5.seconds)
  }

  private def nextEvent(events: LinkedBlockingQueue[Event]): Event = {
    val event = events.poll(5, TimeUnit.SECONDS)
    assert(event != null, "timed out waiting for serial connection event")
    event
  }

  private class ConnectionParent(protocol: Protocol.ProtocolParam,
                                 portFactory: HoribaSerialConnection.PortFactory,
                                 events: LinkedBlockingQueue[Event]) extends Actor {
    override def preStart(): Unit = {
      context.actorOf(HoribaSerialConnection.props(protocol, portFactory))
    }

    override def receive: Receive = {
      case message => events.offer((sender(), message))
    }
  }

  private class FakeSerialPort extends HoribaSerialPort {
    val opened = new LinkedBlockingQueue[(Int, Int)]()
    val incoming = new LinkedBlockingQueue[Array[Byte]]()
    val writes = new LinkedBlockingQueue[Array[Byte]]()
    val closed = new CountDownLatch(1)

    override def read(): Array[Byte] = Option(incoming.poll()).getOrElse(Array.empty[Byte])
    override def write(data: Array[Byte]): Unit = writes.offer(data.clone())
    override def close(): Unit = closed.countDown()
  }
}