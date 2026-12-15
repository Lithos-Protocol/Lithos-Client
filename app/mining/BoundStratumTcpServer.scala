package mining

import com.github.benmanes.caffeine.cache.{Cache, Caffeine}
import com.redbottledesign.bitcoin.rpc.stratum.transport.tcp.{StratumTcpServer, StratumTcpServerConnection}
import org.slf4j.{Logger, LoggerFactory}

import java.net.{InetAddress, ServerSocket, SocketException}
import java.util.concurrent.TimeUnit

/**
 * A JStratum server that listens on one chosen local address. JStratum's own `startListening(port)`
 * always binds every interface; this runs the same accept loop on a socket bound to `bindAddress`.
 * It also keeps a silent rig for [[BoundStratumTcpServer.IdleTimeoutMinutes]] rather than JStratum's 5.
 */
abstract class BoundStratumTcpServer extends StratumTcpServer {

  private val bindLogger: Logger = LoggerFactory.getLogger("MiningStratumServer")

  /**
   * JStratum's connection map, with JStratum's own expiry listener closing a rig that sent nothing for
   * the idle timeout. With reduced share messages a rig speaks only to submit a share, often more
   * than 5 minutes apart, and a submit from a forgotten rig closes its connection. Runs inside
   * JStratum's constructor, so it must not read this class's fields.
   */
  override protected def createConnectionMap(): Cache[String, StratumTcpServerConnection] =
    Caffeine.newBuilder()
      .expireAfterAccess(BoundStratumTcpServer.IdleTimeoutMinutes, TimeUnit.MINUTES)
      .removalListener[String, StratumTcpServerConnection](new ConnectionExpirationListener {})
      .build[String, StratumTcpServerConnection]()

  /**
   * Binds `bindAddress`:`port` and accepts rigs until [[stopListening]] closes the socket, then
   * returns normally. Throws if the bind fails, or if accepting fails while still listening.
   */
  def startListening(port: Int, bindAddress: String): Unit = {
    if (isListening) throw new IllegalStateException("The server is already listening for connections.")
    // 50 is the JDK's default backlog, which JStratum's own loop uses.
    setServerSocket(new ServerSocket(port, 50, InetAddress.getByName(bindAddress)))
    bindLogger.info(s"Mining server listening on $bindAddress, port ${getServerSocket.getLocalPort}")
    try {
      while (isListening) {
        val connection = createConnection(getServerSocket.accept())
        acceptConnection(connection)
        connection.open()
      }
    } catch {
      case _: SocketException if !isListening => ()
    }
  }
}

object BoundStratumTcpServer {

  /**
   * Minutes a rig may send nothing before its connection is closed. At the recommended 17 super shares
   * per two-hour window, a rig reporting only super shares submits every 7 minutes on average.
   */
  val IdleTimeoutMinutes: Long = 60
}
