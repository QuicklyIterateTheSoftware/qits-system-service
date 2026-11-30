package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import eu.wohlben.qits.system.targets.control.SlotAllocator.Memory;
import eu.wohlben.qits.system.targets.entity.SlotType;
import eu.wohlben.qits.system.targets.entity.Target;
import java.util.EnumMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link SlotAllocator#slotsByMemory} and the effective total it feeds ({@link
 * Target#effectiveSlots}, qits-2940) as a table. The live figures of 2026-11-30 first: the
 * workstation's runner said 6 slots and ws-proof's 8, and nothing the memory reported ever moved
 * either.
 */
class SlotsByMemoryTest {

  private static final long GIB = 1024L * 1024 * 1024;
  private static final long RESERVE = 2 * GIB;
  private static final long BUILDER = 8 * GIB;
  private static final long LEASE = 6 * GIB;

  /** 31.2 GiB of MemTotal; its root memory.max is max. */
  private static final long WORKSTATION_MEMORY = (long) (31.2 * GIB);

  /** ws-proof's root memory.max of 42 GiB under 62.2 GiB of MemTotal. */
  private static final long WS_PROOF_MEMORY_MAX = 42 * GIB;

  private static final long WS_PROOF_MEMORY_TOTAL = (long) (62.2 * GIB);

  private static Map<SlotType, Integer> counts(
      Integer ci, Integer workspace, Integer desk, Integer agent) {
    Map<SlotType, Integer> counts = new EnumMap<>(SlotType.class);
    counts.put(SlotType.CI, ci);
    counts.put(SlotType.WORKSPACE, workspace);
    counts.put(SlotType.DESK, desk);
    counts.put(SlotType.AGENT, agent);
    return counts;
  }

  private static Map<SlotType, Long> prices(long each, SlotType... types) {
    Map<SlotType, Long> prices = new EnumMap<>(SlotType.class);
    for (SlotType type : types) {
      prices.put(type, each);
    }
    return prices;
  }

  private static Long capacity(Long... figures) {
    return Memory.capacity(RESERVE, figures);
  }

  // --- the live targets -------------------------------------------------------------------------

  @Test
  void theWorkstationHoldsThreeSixGigCiLeasesNotTheSixItsRunnerSays() {
    // 31.2 − 2 = 29.2 GiB, less the 8 GiB builder: 21.2 GiB, three 6g CI leases. Only CI runs there.
    assertEquals(
        3,
        SlotAllocator.slotsByMemory(
            capacity(null, WORKSTATION_MEMORY),
            BUILDER,
            counts(0, 0, 0, 0),
            counts(6, 0, 0, 0),
            prices(LEASE, SlotType.values())));
  }

  @Test
  void wsProofHoldsFiveNotTheEightItsRunnerSays() {
    // min(42, 62.2) − 2 = 40 GiB; CI is reserved, so the builder comes off for WORKSPACE too: 32 GiB.
    assertEquals(
        5,
        SlotAllocator.slotsByMemory(
            capacity(WS_PROOF_MEMORY_MAX, WS_PROOF_MEMORY_TOTAL),
            BUILDER,
            counts(2, 1, 0, 0),
            counts(null, null, 0, 0),
            prices(LEASE, SlotType.CI, SlotType.WORKSPACE)));
  }

  // --- what it cannot derive --------------------------------------------------------------------

  @Test
  void noMemoryReportedDerivesNothing() {
    assertNull(
        SlotAllocator.slotsByMemory(
            capacity(), BUILDER, counts(0, 0, 0, 0), null, prices(LEASE, SlotType.CI)));
  }

  @Test
  void noPriceAnywhereDerivesNothing() {
    assertNull(
        SlotAllocator.slotsByMemory(
            capacity(WORKSTATION_MEMORY), BUILDER, counts(0, 0, 0, 0), null, Map.of()));
    assertNull(
        SlotAllocator.slotsByMemory(
            capacity(WORKSTATION_MEMORY),
            BUILDER,
            counts(0, 0, 0, 0),
            null,
            prices(0, SlotType.values())),
        "a charge of 0 is no price");
  }

  // --- which types count ------------------------------------------------------------------------

  @Test
  void aTypeWithAMaximumOfZeroIsExcluded() {
    // 4g desks would fit seven; the desk never runs here, so the 6g CI leases decide: three.
    Map<SlotType, Long> prices = prices(LEASE, SlotType.CI);
    prices.put(SlotType.DESK, 4 * GIB);
    assertEquals(
        7,
        SlotAllocator.slotsByMemory(
            capacity(WORKSTATION_MEMORY), BUILDER, counts(0, 0, 0, 0), null, prices));
    assertEquals(
        3,
        SlotAllocator.slotsByMemory(
            capacity(WORKSTATION_MEMORY),
            BUILDER,
            counts(0, 0, 0, 0),
            counts(null, null, 0, null),
            prices));
  }

  @Test
  void theBuilderIsChargedForCiOrOnceCiIsReserved() {
    Long workstation = capacity(WORKSTATION_MEMORY);
    // A workspace-only target never starts the builder: 29.2 / 6 = 4.
    assertEquals(
        4,
        SlotAllocator.slotsByMemory(
            workstation, BUILDER, counts(0, 0, 0, 0), null, prices(LEASE, SlotType.WORKSPACE)));
    // CI reserved: the runner keeps the builder up, so it comes off the workspace's too: 3.
    assertEquals(
        3,
        SlotAllocator.slotsByMemory(
            workstation, BUILDER, counts(1, 0, 0, 0), null, prices(LEASE, SlotType.WORKSPACE)));
    // CI priced but not reserved: CI pays the builder (3), the workspace does not (4); the most wins.
    assertEquals(
        4,
        SlotAllocator.slotsByMemory(
            workstation,
            BUILDER,
            counts(0, 0, 0, 0),
            null,
            prices(LEASE, SlotType.CI, SlotType.WORKSPACE)));
    // An older runner reports no builder: nothing is charged for it.
    assertEquals(
        4,
        SlotAllocator.slotsByMemory(
            workstation, 0, counts(0, 0, 0, 0), null, prices(LEASE, SlotType.CI)));
  }

  @Test
  void aBuilderLargerThanTheMemoryHoldsNone() {
    assertEquals(
        0,
        SlotAllocator.slotsByMemory(
            capacity(8 * GIB), BUILDER, counts(0, 0, 0, 0), null, prices(LEASE, SlotType.CI)));
  }

  // --- the effective total ----------------------------------------------------------------------

  @Test
  void theEffectiveTotalIsTheSmallerOfSettingAndMemoryElseTheHello() {
    assertEquals(2, Target.effectiveSlots(2, 3, 6));
    assertEquals(Target.SlotsSource.SETTING, Target.slotsSource(2, 3));
    assertEquals(3, Target.effectiveSlots(4, 3, 6));
    assertEquals(Target.SlotsSource.MEMORY, Target.slotsSource(4, 3));
    assertEquals(3, Target.effectiveSlots(null, 3, 6));
    assertEquals(Target.SlotsSource.MEMORY, Target.slotsSource(null, 3));
    assertEquals(3, Target.effectiveSlots(3, 3, 6), "a tie is the setting's");
    assertEquals(Target.SlotsSource.SETTING, Target.slotsSource(3, 3));
    assertEquals(8, Target.effectiveSlots(8, null, 6), "a setting above the hello still holds");
    assertEquals(Target.SlotsSource.SETTING, Target.slotsSource(8, null));
    assertEquals(6, Target.effectiveSlots(null, null, 6));
    assertEquals(Target.SlotsSource.REPORTED, Target.slotsSource(null, null));
    assertEquals(0, Target.effectiveSlots(null, null, null), "before any hello");
  }
}
