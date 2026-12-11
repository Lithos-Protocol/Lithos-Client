package transactions.batching.tracking

import java.lang.instrument.Instrumentation
import java.lang.reflect.Modifier
import java.util.IdentityHashMap
import node.model._

/**
 * Offline retained graph probe for Java 17. Package this object's forwarder as Premain-Class,
 * run with -javaagent and --add-opens=java.base/java.lang=ALL-UNNAMED. No heap sampling,
 * GC deltas, node or wallet. Each reachable object is charged exactly once per scenario.
 */
object CandidateTrackerSizing {
  import CandidateTracker._

  private var instrument: Instrumentation = _
  def premain(args: String, instrumentation: Instrumentation): Unit = instrument = instrumentation

  private def retained(root: AnyRef): Long = {
    val visited = new IdentityHashMap[AnyRef, AnyRef]()
    def visit(o: AnyRef): Long = {
      if (o == null || visited.put(o, o) != null) return 0L
      var bytes = instrument.getObjectSize(o)
      if (o.getClass.isArray) {
        if (!o.getClass.getComponentType.isPrimitive) o.asInstanceOf[Array[AnyRef]].foreach(v => bytes += visit(v))
      } else {
        var c: Class[_] = o.getClass
        while (c != null) {
          c.getDeclaredFields.filterNot(f => Modifier.isStatic(f.getModifiers) || f.getType.isPrimitive).foreach { f =>
            f.setAccessible(true)
            bytes += visit(f.get(o))
          }
          c = c.getSuperclass
        }
      }
      bytes
    }
    visit(root)
  }

  private def id(i: Int): String = f"$i%064x"
  private def box(i: Int, tree: String, count: Int, chars: Int, tokens: Int): IndexedBox =
    IndexedBox(NodeBox(id(i), id(i + 10000), 2000000L, 0, 1, tree,
      Vector.tabulate(tokens)(j => NodeAsset(id(i + 20000 + j), 1L)),
      NodeRegisters.fromOrdered(Vector.fill(count)("a" * chars))), "", 1, i)

  private def protocol(n: Int): Protocol = {
    val live = "a" * 2400
    val gate = "b" * 3000
    val positions = Vector.tabulate(n)(i => i.toLong -> id(i)).toMap
    val queue = Vector.tabulate(10)(i => i.toLong -> box(i, gate, 4, 50, 2)).toMap
    val active = Vector.tabulate(100)(i => box(i + 100, live, 5, 50, 2))
    Protocol(box(500, "a" * 2400, 4, 1700, 4), box(501, "c" * 2000, 5, 100, 1),
      active.map(b => b.boxId -> b).toMap, Map.empty, positions, queue)
  }

  def main(args: Array[String]): Unit = {
    require(instrument != null, "supply -javaagent")
    val trees = Vector.tabulate(10)(i => id(i) + "b" * 4000)
    def market(n: Int, generation: Int): Market = {
      val pins = Vector.tabulate(4)(i => id(i) -> box(i, "f" * 4000, 5, 150, 3)).toMap
      Market(pins, trees.zipWithIndex.map { case (tree, t) =>
        tree -> Vector.tabulate(n)(i => box(i + 100 * t + 1000 * generation, tree, 4, 100, 2))
      }.toMap)
    }
    def versions(n: Int, churn: Boolean): Version[Market] = {
      val v = Version(1, id(1), market(n, 0), 1, Vector.empty)
      (2 to 3).foldLeft(v)((s, i) => s.next(i, id(i), if (churn) market(n, i) else s.value))
    }
    val typical = protocol(100)
    val full = protocol(MaxPositions)
    println(s"protocol100=${retained(typical)} protocol4096=${retained(full)}")
    println(s"light=${retained(typical -> versions(5, false))} populated=${retained(full -> versions(96, false))}" +
      s" churn=${retained(full -> versions(96, true))}")
  }
}
