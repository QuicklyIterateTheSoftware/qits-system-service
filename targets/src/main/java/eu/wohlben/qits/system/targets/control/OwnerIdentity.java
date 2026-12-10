package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.auth.MachineIdentity;
import eu.wohlben.qits.system.targets.entity.SlotType;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.util.Locale;
import java.util.Optional;

/**
 * <b>Who a lease belongs to</b> — never the body's say. The caller's service-client application is
 * its bearer's client id (qits-idp sets a {@code client_credentials} token's {@code sub} to it)
 * without the deployer's {@code <environment>-} prefix: {@code dev-qits-ci} is {@code qits-ci}. A
 * caller behind the forward-auth headers is named by its principal, the same string.
 *
 * <p>{@code qits.system.targets.tenants.<app>=<TYPE>} decides which slot type each application may
 * lease. Any other caller is 403 {@link TargetRefusal#NOT_A_TENANT}; a tenant asking for another type
 * is 403 {@link TargetRefusal#SLOT_TYPE_NOT_YOURS}.
 */
@ApplicationScoped
public class OwnerIdentity {

  @Inject TargetsConfig config;

  /** The caller's client id: the bearer's {@code sub}, else its principal name; null for nobody. */
  public String clientId(SecurityIdentity identity) {
    if (identity == null || identity.isAnonymous()) {
      return null;
    }
    Optional<String> subject =
        MachineIdentity.isMachine(identity) ? MachineIdentity.claim(identity, "sub") : Optional.empty();
    return subject.orElseGet(() -> identity.getPrincipal().getName());
  }

  /** The caller's application: its client id without the {@code <environment>-} prefix. */
  public String application(SecurityIdentity identity) {
    return application(clientId(identity), config.environment());
  }

  /** {@link #application(SecurityIdentity)} over bare strings. */
  public static String application(String clientId, String environment) {
    if (clientId == null || clientId.isBlank()) {
      return null;
    }
    String id = clientId.trim().toLowerCase(Locale.ROOT);
    String prefix = environment == null ? "" : environment.trim().toLowerCase(Locale.ROOT) + "-";
    return !prefix.equals("-") && id.startsWith(prefix) && id.length() > prefix.length()
        ? id.substring(prefix.length())
        : id;
  }

  /** The slot types {@code application} may lease (comma-separated in config), in config order. */
  public java.util.Set<SlotType> tenantTypes(String application) {
    if (application == null) {
      return java.util.Set.of();
    }
    String raw = config.tenants().get(application);
    if (raw == null || raw.isBlank()) {
      return java.util.Set.of();
    }
    java.util.Set<SlotType> out = new java.util.LinkedHashSet<>();
    for (String part : raw.split(",")) {
      SlotType parsed = SlotType.parse(part);
      if (parsed != null) {
        out.add(parsed);
      }
    }
    return java.util.Collections.unmodifiableSet(out);
  }

  /** The primary slot type {@code application} may lease, or empty. */
  public Optional<SlotType> tenantType(String application) {
    return tenantTypes(application).stream().findFirst();
  }

  /**
   * The caller's application, refused unless it is a tenant allowed {@code type}.
   *
   * @throws TargetRefusal 403 NOT_A_TENANT or SLOT_TYPE_NOT_YOURS
   */
  public String requireTenantOf(SecurityIdentity identity, SlotType type) {
    String application = application(identity);
    java.util.Set<SlotType> allowed = tenantTypes(application);
    if (allowed.isEmpty()) {
      throw TargetRefusal.forbidden(
          TargetRefusal.NOT_A_TENANT,
          "Caller "
              + (application == null ? "(anonymous)" : application)
              + " leases no slot type here");
    }
    if (type != null && !allowed.contains(type)) {
      String allowedNames =
          allowed.stream().map(SlotType::name).collect(java.util.stream.Collectors.joining(", "));
      throw TargetRefusal.forbidden(
          TargetRefusal.SLOT_TYPE_NOT_YOURS,
          application + " may lease " + allowedNames + " slots, not " + type.name());
    }
    return application;
  }
}
