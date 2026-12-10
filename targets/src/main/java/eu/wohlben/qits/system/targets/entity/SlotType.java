package eu.wohlben.qits.system.targets.entity;

import java.util.Locale;

/**
 * The five kinds of work a target runs. Each is leased by its own applications ({@code
 * qits.system.targets.tenants.<app>=<TYPE>}), and each has its own image prefix ({@code
 * qits.system.targets.slot-images.<type>}) and its own container policy in the runner.
 *
 * <p>{@link #RELEASE} (qits-3371) is not counted in slots: a target offers release memory in MB,
 * and a RELEASE lease takes the MB it asks for ({@code SlotAllocator}).
 */
public enum SlotType {
  CI,
  WORKSPACE,
  DESK,
  AGENT,
  /** A release step of qits-release: counted in MB of release memory, not in slots. */
  RELEASE,
  /** A platform-owned image build of qits-release: counted in MB of release memory, not in slots. */
  IMAGE_BUILD;

  /**
   * The lower-case spelling config keys and wire maps use: {@code ci}, {@code workspace}, {@code
   * desk}, {@code agent}, {@code release}, {@code image_build}.
   */
  public String key() {
    return name().toLowerCase(Locale.ROOT);
  }

  /** Whether a lease of this type runs a coding agent and so needs a signed-in target. */
  public boolean needsSignIn() {
    return this == WORKSPACE || this == DESK || this == AGENT;
  }

  /** Whether a lease of this type takes a slot. RELEASE and IMAGE_BUILD take release memory instead. */
  public boolean countsSlots() {
    return !usesReleaseMemory();
  }

  /** Whether a lease of this type draws from a target's release memory pool. */
  public boolean usesReleaseMemory() {
    return this == RELEASE || this == IMAGE_BUILD;
  }

  /** The type a wire or config value names, or null. Case-insensitive. */
  public static SlotType parse(String value) {
    if (value == null) {
      return null;
    }
    for (SlotType type : values()) {
      if (type.name().equalsIgnoreCase(value.trim())) {
        return type;
      }
    }
    return null;
  }
}
