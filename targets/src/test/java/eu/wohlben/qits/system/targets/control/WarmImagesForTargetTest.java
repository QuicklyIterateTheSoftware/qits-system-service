package eu.wohlben.qits.system.targets.control;

import static org.junit.jupiter.api.Assertions.assertEquals;

import eu.wohlben.qits.system.targets.entity.SlotType;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link WarmImages#forTarget}: a target keeps warm only the images of the types it can ever run.
 * A type it can never run adds no image (qits-3696).
 */
class WarmImagesForTargetTest {

  private static final Map<SlotType, String> WARM = warm();

  private static Map<SlotType, String> warm() {
    Map<SlotType, String> warm = new EnumMap<>(SlotType.class);
    warm.put(SlotType.CI, "ci:1");
    warm.put(SlotType.WORKSPACE, "workspace:1");
    warm.put(SlotType.DESK, "desk:1");
    warm.put(SlotType.AGENT, "agent:1");
    return warm;
  }

  private static Map<SlotType, Integer> of(SlotType type, int value) {
    Map<SlotType, Integer> map = new EnumMap<>(SlotType.class);
    map.put(type, value);
    return map;
  }

  @Test
  void aTargetWithNoLimitsKeepsEveryImageWarm() {
    assertEquals(
        List.of("ci:1", "workspace:1", "desk:1", "agent:1"),
        WarmImages.forTarget(4, Map.of(), null, WARM));
  }

  @Test
  void aTypeWithMaximumZeroAddsNoImage() {
    assertEquals(
        List.of("ci:1", "desk:1", "agent:1"),
        WarmImages.forTarget(4, Map.of(), of(SlotType.WORKSPACE, 0), WARM));
  }

  @Test
  void aMaximumAboveZeroKeepsTheImage() {
    assertEquals(
        List.of("ci:1", "workspace:1", "desk:1", "agent:1"),
        WarmImages.forTarget(4, Map.of(), of(SlotType.WORKSPACE, 1), WARM));
  }

  @Test
  void aTargetWithNoSlotsKeepsNothingWarm() {
    assertEquals(List.of(), WarmImages.forTarget(0, Map.of(), null, WARM));
  }

  @Test
  void reservationsThatLeaveATypeNoRoomDropItsImage() {
    // T=2, both reserved for CI: no other type ever fits.
    assertEquals(List.of("ci:1"), WarmImages.forTarget(2, of(SlotType.CI, 2), null, WARM));
  }

  @Test
  void everyTypeAtMaximumZeroKeepsNothingWarm() {
    Map<SlotType, Integer> none = new EnumMap<>(SlotType.class);
    for (SlotType type : SlotType.values()) {
      none.put(type, 0);
    }
    assertEquals(List.of(), WarmImages.forTarget(4, Map.of(), none, WARM));
  }
}
