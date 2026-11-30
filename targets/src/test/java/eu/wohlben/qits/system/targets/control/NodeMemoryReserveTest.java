package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.system.targets.control.SlotAllocator.Decision;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Memory;
import eu.wohlben.qits.system.targets.control.SlotAllocator.Request;
import eu.wohlben.qits.system.targets.control.SlotAllocator.TargetSlots;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A target's own node memory reserve (qits-2844). Target localhost is the platform host: 16 GiB of
 * MemTotal, the platform's swarm services running uncapped beside its leases (about 6.3 GB of JVM
 * committed memory alone). The global 2g reserve sized it at 14 GiB and granted a 4g desk and a 4g
 * agent, and the host swapped; a 10g reserve of its own sizes it at 6 GiB, which holds one.
 */
class NodeMemoryReserveTest {

  private static final UUID LOCALHOST = UUID.fromString("00000000-0000-0000-0000-00000000000a");

  private static final long GIB = 1024L * 1024 * 1024;

  private static final long FOUR_G = 4 * GIB;

  private static final Instant T0 = Instant.parse("2026-11-30T08:00:00Z");

  private static final long GLOBAL = DockerSizes.parse("2g").getAsLong();

  private static Target localhost(Long ownReserve) {
    Target row = new Target();
    row.id = LOCALHOST;
    row.name = "localhost";
    row.slotsTotal = 4;
    row.memoryTotalBytes = 16 * GIB;
    row.nodeMemoryReserveBytes = ownReserve;
    return row;
  }

  private static Map<SlotType, Integer> none() {
    Map<SlotType, Integer> counts = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      counts.put(type, 0);
    }
    return counts;
  }

  /** The row as a pass places against it: connected, signed in, nothing running. */
  private static TargetSlots slots(Target row) {
    return new TargetSlots(
        row.id,
        row.name,
        row.slotsTotal,
        none(),
        null,
        none(),
        true,
        false,
        true,
        new Memory(TargetAllocation.capacityOf(row, GLOBAL), 0, Map.of()));
  }

  private static List<Decision> deskThenAgent(Target row) {
    return SlotAllocator.allocate(
        List.of(slots(row)),
        List.of(
            new Request(UUID.randomUUID(), SlotType.DESK, 0, T0, null, FOUR_G),
            new Request(UUID.randomUUID(), SlotType.AGENT, 0, T0.plusSeconds(1), null, FOUR_G)));
  }

  @Test
  void theGlobalReserveGrantsTheSwappingDeskAndAgent() {
    Target row = localhost(null);
    assertEquals(2 * GIB, TargetAllocation.nodeMemoryReserve(row, GLOBAL));
    assertEquals(14 * GIB, TargetAllocation.capacityOf(row, GLOBAL));
    List<Decision> decisions = deskThenAgent(row);
    assertEquals(
        List.of(true, true), decisions.stream().map(Decision::granted).toList());
  }

  @Test
  void aTenGOwnReserveHoldsTheSecondFourGLeaseBack() {
    Target row = localhost(10 * GIB);
    assertEquals(10 * GIB, TargetAllocation.nodeMemoryReserve(row, GLOBAL));
    assertEquals(6 * GIB, TargetAllocation.capacityOf(row, GLOBAL));
    List<Decision> decisions = deskThenAgent(row);
    assertEquals(
        List.of(true, false), decisions.stream().map(Decision::granted).toList());
    assertEquals(LOCALHOST, decisions.get(0).targetId());
    assertEquals("no target has memory for a 4g AGENT lease", decisions.get(1).detail());
  }

  @Test
  void anOwnReserveOfZeroIsZeroNotTheGlobal() {
    Target row = localhost(0L);
    assertEquals(0L, TargetAllocation.nodeMemoryReserve(row, GLOBAL));
    assertEquals(16 * GIB, TargetAllocation.capacityOf(row, GLOBAL));
  }

  @Test
  void aTargetThatReportsNoMemoryStaysUnsizedWhateverItsReserve() {
    Target row = localhost(10 * GIB);
    row.memoryTotalBytes = null;
    assertEquals(null, TargetAllocation.capacityOf(row, GLOBAL));
  }
}
