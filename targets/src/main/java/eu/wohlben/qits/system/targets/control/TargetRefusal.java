package eu.wohlben.qits.system.targets.control;

import eu.wohlben.qits.system.error.SystemException;

/**
 * Every refusal of the targets doors: a status, and the code a client branches on where there is
 * one. It travels through the service's one {@code SystemExceptionMapper}, so it answers {@code
 * {"code": …, "message": …}} like every other refusal here.
 */
public class TargetRefusal extends SystemException {

  private static final long serialVersionUID = 1L;

  public static final String RESERVATIONS_EXCEED_TOTAL = "RESERVATIONS_EXCEED_TOTAL";

  /** A node mirror reset naming an option there is no reset of (qits-3021). */
  public static final String UNKNOWN_MIRROR = "UNKNOWN_MIRROR";
  public static final String MAXIMUM_BELOW_RESERVATION = "MAXIMUM_BELOW_RESERVATION";

  /**
   * A patch whose maximums or reservations the target's reported memory can never hold
   * (qits-2581, 400): the message names the limit, see {@link SlotAllocator#settingsRefusal}.
   */
  public static final String SLOTS_EXCEED_MEMORY = "SLOTS_EXCEED_MEMORY";
  public static final String TARGET_BUSY = "TARGET_BUSY";
  public static final String TARGET_UNAVAILABLE = "TARGET_UNAVAILABLE";
  public static final String LEASE_EXISTS = "LEASE_EXISTS";
  public static final String SLOT_TYPE_NOT_YOURS = "SLOT_TYPE_NOT_YOURS";
  public static final String NOT_A_TENANT = "NOT_A_TENANT";
  public static final String NOT_YOUR_LEASE = "NOT_YOUR_LEASE";
  public static final String IMAGE_NOT_ALLOWED = "IMAGE_NOT_ALLOWED";
  public static final String ENV_KEY_NOT_ALLOWED = "ENV_KEY_NOT_ALLOWED";
  public static final String WORK_VOLUME_IN_USE = "WORK_VOLUME_IN_USE";

  /** A hold of a work volume that is marked for purging (qits-3371, 409). */
  public static final String WORK_VOLUME_PURGING = "WORK_VOLUME_PURGING";

  /** A hold of a work volume when no available target offers release memory (qits-3371, 409). */
  public static final String NO_RELEASE_TARGET = "NO_RELEASE_TARGET";

  /** A patch whose release memory is above the target's memory (qits-3371, 400). */
  public static final String RELEASE_MEMORY_EXCEEDS_MEMORY = "RELEASE_MEMORY_EXCEEDS_MEMORY";

  /**
   * A patch that leaves a target offering release memory without its git or artifacts node mirror
   * (qits-3377, 409): a release step has no token, so it reads dependencies only through the
   * artifacts mirror, and its checkout fetches the bulk of a repository from the git mirror.
   */
  public static final String RELEASE_NEEDS_MIRRORS = "RELEASE_NEEDS_MIRRORS";

  /**
   * A RELEASE lease or a held work volume whose work key does not start with {@code rel-}
   * (qits-3408, 400): the runner names a release request's volume {@code rel-<request>}.
   */
  public static final String NOT_A_RELEASE_WORK_KEY = "NOT_A_RELEASE_WORK_KEY";

  /** A step log page asked of a lease that is not RELEASE (qits-3408, 409). */
  public static final String NOT_A_RELEASE_LEASE = "NOT_A_RELEASE_LEASE";

  /**
   * A step log page of a lease there is none of for the caller (qits-3497, 404): unknown, not a
   * UUID, or another application's, which reads as none as {@code GET /leases/{id}} answers it.
   */
  public static final String NO_SUCH_LEASE = "NO_SUCH_LEASE";

  /**
   * A step log page of a lease whose step has not started (qits-3497, 404): QUEUED, on no target,
   * or GRANTED with no container yet. Asking again later can answer a page.
   */
  public static final String STEP_NOT_STARTED = "STEP_NOT_STARTED";

  /**
   * A step log page of a lease past running whose container is not there (qits-3497, 404): it was
   * removed, or never made. Asking again will not answer a page.
   */
  public static final String STEP_LOG_GONE = "STEP_LOG_GONE";
  /** A refresh of a lease that is not RUNNING (qits-2091): only a running container is recreated. */
  public static final String LEASE_NOT_RUNNING = "LEASE_NOT_RUNNING";
  public static final String TARGET_NAME_TAKEN = "TARGET_NAME_TAKEN";
  public static final String ALREADY_REGISTERED = "ALREADY_REGISTERED";
  public static final String RUNNER_PLANE_UNCONFIGURED = "RUNNER_PLANE_UNCONFIGURED";
  public static final String COMMISSIONING_OFF = "COMMISSIONING_OFF";
  public static final String IDP_REFUSED = "IDP_REFUSED";
  public static final String SIGN_IN_RUNNING = "SIGN_IN_RUNNING";
  public static final String SIGN_IN_NOT_FOUND = "SIGN_IN_NOT_FOUND";
  public static final String SIGN_IN_NOT_AWAITING_CODE = "SIGN_IN_NOT_AWAITING_CODE";

  /** The runner refused a docker request: its own container, or a malformed argument. */
  public static final String DOCKER_REFUSED = "DOCKER_REFUSED";

  /** Docker on the target could not answer (502). */
  public static final String DOCKER_FAILED = "DOCKER_FAILED";

  /** The runner did not answer a docker request in time (504). */
  public static final String DOCKER_TIMEOUT = "DOCKER_TIMEOUT";

  private final int status;
  private final String code;

  public TargetRefusal(int status, String code, String message) {
    super(message);
    this.status = status;
    this.code = code;
  }

  public static TargetRefusal badRequest(String message) {
    return new TargetRefusal(400, null, message);
  }

  public static TargetRefusal badRequest(String code, String message) {
    return new TargetRefusal(400, code, message);
  }

  public static TargetRefusal notFound(String message) {
    return new TargetRefusal(404, null, message);
  }

  public static TargetRefusal notFound(String code, String message) {
    return new TargetRefusal(404, code, message);
  }

  public static TargetRefusal forbidden(String code, String message) {
    return new TargetRefusal(403, code, message);
  }

  public static TargetRefusal conflict(String code, String message) {
    return new TargetRefusal(409, code, message);
  }

  @Override
  public int status() {
    return status;
  }

  @Override
  public String code() {
    return code;
  }
}
