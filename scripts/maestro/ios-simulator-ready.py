"""Sample simulator readiness inside the bootstrap supervisor's boot deadline."""

from concurrent.futures import ThreadPoolExecutor
import errno
import os
import subprocess
import sys
import time
import uuid

MAX_LATENCY = 3
PROBE_RESERVE_SECONDS = 90
READINESS_STARTED = time.monotonic()
HOSTED_STAGE_LIMIT = MAX_LATENCY / 3
# First-boot calendar and widget work also competes with UI probes.
# Match ps ucomm exactly, including its truncated extraction service name.
# Health indexing can start during boot or later during driver installation.
HEALTH_SERVICES = frozenset(("healthappd", "healthd"))
# Watch sync can compete with WebKit even after driver installation.
PAIRING_SERVICES = frozenset(("pairedsyncd",))
# These stock extensions can start late in boot and relaunch during
# driver installation. Match only their exact, truncated ps names.
LATE_WIDGETS = frozenset((
    "SleepWidgetExten", "HealthBalanceWid", "HealthCycleTrack", "HealthMentalHeal", "HealthMedication", "PhotosReliveWidg", "ShortcutsWidgetE",
))
# Stock wallpaper extensions can compete with both boot and XCTest.
# Match only observed ps names, never PosterBoard or SpringBoard.
WALLPAPER_EXTENSIONS = frozenset((
    "Unity2025Poster", "CollectionsPoste", "InfographPoster", "MercuryPosterExt",
    "UnityPoster", "WeatherPoster", "GradientPosterEx", "ExtragalacticPos",
    "PhotosPosterProv", "PridePosterExten", "EmojiPosterExten",
))
# Nice alone left wallpaper work competing with system app startup.
BACKGROUND_IO_SERVICES = HEALTH_SERVICES | PAIRING_SERVICES | LATE_WIDGETS | WALLPAPER_EXTENSIONS | frozenset((
    # iOS 18.5 can still start searchd and parsecd despite boot exclusions.
    "searchd", "parsecd", "STExtractionServ", "diagnosticd", "amsengagementd", "mobileassetd", "assetsd", "triald",
    # CloudKit sync and associated domain registration compete with
    # guest preference reads during first boot.
    # Leave shared network, trust and push services at normal priority.
    "cloudd", "swcd",
    # Match the observed truncated guest name, not the shared accountsd.
    "AccountSubscribe",
    # Stock widgets compete with readiness probes during the first boot.
    # Leave their shared hosts (chronod and SpringBoard) untouched.
    # Calendar, wallpaper and watch assets can load before bootstatus returns.
    "MobileCal", "AegirPoster", "nanotimekitcompa", "WatchEnrollmentS",
    "ScreenTimeWidget", "CalendarWidgetEx", "GeneralMapsWidge", "NewsToday2",
    "FitnessWidget", "com.apple.MapKit", "PeopleWidget_iOS",
))
BACKGROUND_SERVICES = BACKGROUND_IO_SERVICES | frozenset((
    # The engagement extension runs independently of amsengagementd.
    "AMDEngagementExt",
    "NewsTag", "BatteriesAvocado",
))
# Wallpaper and assistant services can start well into XCTest installation.
# Match observed ucomm names only, never PosterBoard or SpringBoard.
DRIVER_BACKGROUND_SERVICES = HEALTH_SERVICES | PAIRING_SERVICES | LATE_WIDGETS | WALLPAPER_EXTENSIONS | frozenset((
    # Leave Siri services at normal priority while first-boot widgets initialize.
    "assistantd", "assistant_servic",
    "AegirPoster", "nanotimekitcompa",
))
REDUCE_MOTION = ("com.apple.Accessibility", "ReduceMotionEnabled")
INVALID_DEVICE = "expected one simulator UUID"
XCRUN_SIMCTL = ("xcrun", "simctl")
CORE_SIMCTL = "/Library/Developer/PrivateFrameworks/CoreSimulator.framework/Versions/A/Resources/bin/simctl"


def probe_command():
    # Xcode's simctl shim can
    # run xcodebuild -runFirstLaunch on each invocation. Avoid repeating that
    # work in parallel on hosted runners with the installed backend.
    if os.environ.get("GITHUB_ACTIONS") != "true" or not os.access(CORE_SIMCTL, os.X_OK):
        return XCRUN_SIMCTL
    if not os.environ.get("DEVELOPER_DIR"):
        try:
            selected = subprocess.check_output(
                ["/usr/bin/xcode-select", "-p"], text=True, timeout=MAX_LATENCY
            ).strip()
        except (OSError, subprocess.SubprocessError):
            return XCRUN_SIMCTL
        if not selected:
            return XCRUN_SIMCTL
        os.environ["DEVELOPER_DIR"] = selected
    print("[bootstrap] using installed CoreSimulator for readiness checks")
    return (CORE_SIMCTL,)


def inherited_descriptor(fd):
    try:
        return fd > 2 and os.get_inheritable(fd)
    except OSError as error:
        # The directory handle itself closes when listdir returns.
        return error.errno != errno.EBADF


def probe_launch_options(command):
    # On macOS, close_fds=False lets Python use posix_spawn for the absolute
    # simctl path instead of forking a threaded interpreter on every sample.
    # Check before starting workers. This standalone helper subsequently
    # opens only non-inheritable Python pipes and files.
    if command != (CORE_SIMCTL,) or os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") != "github-hosted":
        return {}
    try:
        if any(inherited_descriptor(int(entry)) for entry in os.listdir("/dev/fd")):
            return {}
    except (OSError, ValueError):
        return {}
    return {"close_fds": False}


PROBE_LAUNCH_OPTIONS = {}


def probe_environment(command):
    # Repeated simctl clients and guest defaults processes both feed
    # diagnosticd. Scope the logging controls to read-only probes, leaving
    # stderr, the preference write, XCTest and the app untouched.
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") != "github-hosted":
        return None
    env = os.environ.copy()
    env.setdefault("OS_ACTIVITY_MODE", "disable")
    if command == "spawn":
        env.setdefault("SIMCTL_CHILD_OS_ACTIVITY_MODE", "disable")
    return env


# Only the caller samples guest preferences. The concurrent worker probes UI.
# Remember key availability for this bootstrap process, never a probe result.
_preference_keys = {}


def observed_preference_key(domain):
    # Match the top-level indentation in defaults output. Never pass an
    # arbitrary key from the guest to simctl or print preference values.
    for key in ("AppleLocale", "AppleLanguages"):
        if any(f"\n    {name} = ".encode() in domain for name in (key, f'"{key}"')):
            return key
    return None


def launch_paired_read(command, options, after_launch, started):
    # Submit the UI query once the slower guest client has actually started.
    # Both processes still share the original preflight deadline.
    with subprocess.Popen(command, **options) as child:
        try:
            after_launch()
            remaining = max(0, MAX_LATENCY - (time.monotonic() - started))
            stdout, _ = child.communicate(timeout=remaining)
        except BaseException:
            child.kill()
            raise
        if child.returncode:
            raise subprocess.CalledProcessError(child.returncode, command)
        return subprocess.CompletedProcess(command, 0, stdout)


def sample(*args, after_launch=None):
    # A late response cannot count. Reap the stale client before sampling
    # again, staying in the supervisor's process group for cancellation.
    # Keep a pipe even for the latency-only global read. On older Python,
    # communicate() waits for pipe EOF, while a timed wait without pipes
    # polls for exit in steps of up to 50 ms against a 500 ms gate.
    # Only decode UI and write confirmation values.
    discard = args[-3:] == ("defaults", "read", "-g")
    # Avoid serializing the entire global domain on every hosted guest
    # launch. Read a single key only if this device reported it first.
    hosted_read = discard and os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted"
    key = _preference_keys.get(args[1]) if hosted_read else None
    if key:
        args = (*args, key)
    start = time.monotonic()
    try:
        command = [*SIMCTL, *args]
        options = dict(stdout=subprocess.PIPE, text=not discard, env=probe_environment(args[0]),
                       **PROBE_LAUNCH_OPTIONS)
        if after_launch is None:
            result = subprocess.run(command, check=True, timeout=MAX_LATENCY, **options)
        else:
            result = launch_paired_read(command, options, after_launch, start)
    except subprocess.TimeoutExpired:
        print(f"[bootstrap] {args[0]} probe exceeded {MAX_LATENCY}s")
        return None
    elapsed = time.monotonic() - start
    print(f"[bootstrap] {args[0]} probe took {elapsed:.2f}s")
    if elapsed >= MAX_LATENCY:
        return None
    if hosted_read and not key:
        key = observed_preference_key(result.stdout)
        if args[1] not in _preference_keys or key:
            print(f"[bootstrap] subsequent preference probes use {key or 'full domain'}")
        _preference_keys[args[1]] = key
    return "" if discard else result.stdout.strip()


def enable_reduce_motion(device):
    try:
        subprocess.run([*SIMCTL, "spawn", device, "defaults", "write",
                        *REDUCE_MOTION, "-bool", "true"], check=True, timeout=MAX_LATENCY)
    except subprocess.TimeoutExpired:
        sys.exit("[bootstrap] Reduce Motion write timed out")


def responsive_appearance(device):
    appearance = sample("ui", device, "appearance")
    if appearance is None:
        return False
    if appearance not in ("light", "dark"):
        sys.exit(f"[bootstrap] invalid UI appearance: {appearance!r}")
    return True


def preference_stage_limit():
    # Keep the same headroom before and after the one-shot write. A slower
    # readback can signal a fresh stall just before XCTest starts.
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        return HOSTED_STAGE_LIMIT / 2
    return HOSTED_STAGE_LIMIT


def responsive_preferences(device, started, hosted):
    read_started = time.monotonic()
    read = sample("spawn", device, "defaults", "read", *REDUCE_MOTION)
    if read is not None and read != "1":
        sys.exit("[bootstrap] Reduce Motion readback did not confirm the write")
    # Count the entire hosted round, including the first write.
    finished = time.monotonic()
    elapsed = finished - started
    # A fast appearance query must not mask a slow simulator process spawn
    # just before XCTest. Apply the same stage limit as hosted preflight.
    if hosted and finished - read_started >= preference_stage_limit():
        print("[bootstrap] slow preference readback, resetting streak")
        return False
    if hosted and elapsed >= MAX_LATENCY:
        print(f"[bootstrap] readiness round took {elapsed:.2f}s, resetting streak")
        return False
    return read is not None


class AppearanceProbe:
    def __init__(self, worker, device):
        self.worker = worker
        self.device = device
        self.future = None

    def submit(self):
        self.future = self.worker.submit(responsive_appearance, self.device)

    def result(self):
        if self.future is None:
            raise RuntimeError("Preflight did not submit the simulator UI probe")
        return self.future.result()


def ready_to_write(device, started, worker):
    # Only the two independent, read-only preflight probes overlap.
    # Join both before mutating preferences and propagate either failure.
    appearance = AppearanceProbe(worker, device)
    args = ("spawn", device, "defaults", "read", "-g")
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        read = sample(*args, after_launch=appearance.submit)
    else:
        appearance.submit()
        read = sample(*args)
    ui_ready = appearance.result()
    if not ui_ready and read is None:
        print("[bootstrap] both probes stalled, pausing before the next sample")
        return None  # Both services stalled. Suppress further spawns until UI recovery.
    # The first hosted round has three serial stages: paired probes,
    # one write and its readback. Reserve two thirds for the latter two.
    return ui_ready and read is not None and time.monotonic() - started < preference_stage_limit()


def load_spike(recent, baseline):
    return recent > 2 * max(baseline, os.cpu_count() or 1)


def selection_overrun():
    # The 300s foreground wait has 60s beyond the 240s boot budget.
    # Selection overlaps asset setup, so its excess is a conservative
    # estimate for pacing only. Both real deadlines stay independent.
    return max(0, int(os.environ.get("CAPGO_IOS_SELECTION_SECONDS", "0")) - 60)


def drain_boot_surge(started, *, after_ui_recovery=False):
    # A short run of fast simctl replies during first boot can precede
    # another stall. Let the host's one-minute load stop climbing before
    # probing again, for at most its first sampling window. Load alone
    # never establishes readiness. The boot supervisor remains in force.
    try:
        previous, baseline, _ = os.getloadavg()
        if after_ui_recovery and not load_spike(previous, baseline):
            return
        interval = 6  # Span a full five-second load update on macOS.
        # A 168 s boot left 72 s, and the first readback still missed
        # confirmation. Reserve 90 s for probes and readbacks by cutting
        # only optional idle time. Unbudgeted callers keep the full window.
        window = 60 - selection_overrun()
        remaining = os.environ.get("CAPGO_IOS_BOOT_REMAINING_SECONDS")
        if remaining is not None:
            window = min(window, int(remaining) - PROBE_RESERVE_SECONDS)
        while time.monotonic() - started < window - interval:
            time.sleep(interval)
            current, baseline, _ = os.getloadavg()
            print(f"[bootstrap] host load after stall: {previous:.2f} -> {current:.2f}")
            # A falling one-minute average can still be more than twice
            # the five-minute average after both simulator services stall.
            if current <= previous and not (after_ui_recovery and load_spike(current, baseline)):
                break
            previous = current
    except OSError:
        print("[bootstrap] host load unavailable, using simulator probes")


def request_background_scheduling(pid):
    # Nice alone leaves first-boot services competing for disk I/O.
    # Darwin background scheduling also throttles I/O where supported.
    try:
        os.setpriority(os.PRIO_DARWIN_PROCESS, pid, os.PRIO_DARWIN_BG)
    except (AttributeError, OSError):
        return False
    return True


BACKGROUND_NICE = 19


def lower_service_priority(pid, name):
    try:
        os.setpriority(os.PRIO_PROCESS, pid, BACKGROUND_NICE)
        applied = True
        if name in BACKGROUND_IO_SERVICES:
            applied = request_background_scheduling(pid)
            outcome = "requested" if applied else "skipped"
            print(f"[bootstrap] {outcome} simulator {name} background scheduling")
        print(f"[bootstrap] lowered simulator {name} priority")
        return applied
    except OSError as error:
        print(f"[bootstrap] skipped {name} priority adjustment: {type(error).__name__}")
        return False


def deprioritize_simulator_background_services(services=BACKGROUND_SERVICES, *, previous=frozenset()):
    # Leave diagnostics running, but give UI and preference work priority.
    # Only disposable hosted jobs have a dedicated simulator. Never adjust
    # the host copy of the service or require elevated privileges.
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") != "github-hosted":
        return set()
    adjusted = set()
    try:
        snapshot = subprocess.check_output(
            ["/bin/ps", "-A", "-o", "pid=,ppid=,nice=,ucomm="], text=True, timeout=MAX_LATENCY
        )
        rows = [line.rstrip().split(maxsplit=3) for line in snapshot.splitlines() if line.strip()]
        processes = {pid: (parent, name, nice) for pid, parent, nice, name in rows if pid.isdecimal() and pid != "0"}
        for pid, (parent, name, nice) in processes.items():
            if name not in services or processes.get(parent, (None, None, None))[1] != "launchd_sim":
                continue
            identity = (pid, parent, name)
            # A service can regain foreground priority without changing PID.
            # Check the same snapshot used for parent and name matching.
            cached = identity in previous and nice == str(BACKGROUND_NICE)
            if identity in previous and not cached:
                print(f"[bootstrap] simulator {name} nice changed to {nice}")
            if cached or lower_service_priority(int(pid), name):
                adjusted.add(identity)
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"[bootstrap] skipped simulator process scan: {type(error).__name__}")
    return adjusted


# Each readiness process handles one simulator. Only the caller scans,
# and the next snapshot replaces the set even when discovery fails.
_readiness_services = frozenset()


def scan_background_services():
    global _readiness_services
    _readiness_services = deprioritize_simulator_background_services(previous=_readiness_services)
    return time.monotonic() + 5 * MAX_LATENCY


def wait_for_ui_recovery(device, drain_until, next_scan):
    # The host process scan does not submit work to CoreSimulator.
    # Count it toward the quiet interval after both clients timed out.
    remaining = drain_until - time.monotonic()
    if remaining > 0:
        time.sleep(remaining)
    # A timed-out spawn may still be queued inside CoreSimulator.
    # Probe only the UI while it is stalled. This sample never
    # counts towards the required paired readiness streak.
    while True:
        started = time.monotonic()
        # A slow UI reply cannot fit in a paired sample. Avoid adding
        # another spawn to the queue until UI alone fits that budget.
        responsive = responsive_appearance(device)
        finished = time.monotonic()
        if responsive and finished - started < preference_stage_limit():
            return next_scan
        next_scan = pause_between_probes(finished, next_scan)


def pause_between_probes(finished, next_scan, *, pause=HOSTED_STAGE_LIMIT, scan_ahead=0):
    # Charge host-side scans to the existing quiet interval.
    if next_scan is not None and finished + scan_ahead >= next_scan:
        next_scan = scan_background_services()
        pause -= time.monotonic() - finished
    if pause > 0:
        time.sleep(pause)
    return next_scan


def sleep_after_scan(finished, pause):
    remaining = pause - (time.monotonic() - finished)
    if remaining > 0:
        time.sleep(remaining)


def recover_preflight(device, surge_start, both_stalled, next_scan=None):
    drain_until = time.monotonic() + MAX_LATENCY if both_stalled else None
    hosted = os.environ.get("GITHUB_ACTIONS") == "true"
    if hosted and not both_stalled and surge_start is not None:
        # Partial stalls have no separate UI recovery gate.
        drain_boot_surge(surge_start)
    # Background services can start after UI recovery while probes are
    # still slow. Space process snapshots by five probe budgets unless
    # both services stall again. No extra sleep is needed.
    if hosted and (both_stalled or surge_start is not None or
                   (next_scan is not None and time.monotonic() >= next_scan)):
        next_scan = scan_background_services()
    if both_stalled:
        next_scan = wait_for_ui_recovery(device, drain_until, next_scan)
        # Charge UI recovery to the original window. Recheck both services
        # after the surge, before allowing the one-shot write.
        if hosted and surge_start is not None:
            drain_boot_surge(surge_start, after_ui_recovery=True)
    return next_scan


def short_probe_window():
    remaining = os.environ.get("CAPGO_IOS_BOOT_REMAINING_SECONDS")
    if remaining is None:
        return False
    # The shell exports whole seconds once, before this helper starts.
    # Account for time spent probing without moving the supervisor deadline.
    elapsed = int(time.monotonic() - READINESS_STARTED)
    return int(remaining) - selection_overrun() - elapsed < PROBE_RESERVE_SECONDS


def pace_recovery_sample(started, interval, *, slow_pairs=0, finished=None):
    # Space sample starts while guaranteeing a quiet stage after each reply.
    if finished is None:
        finished = time.monotonic()
    elapsed = finished - started
    # Repeated subsecond misses can consume the whole boot budget in
    # pauses. After three misses, keep just the quiet stage for these
    # replies. Preserve full backoff for stalls and spacing for successes.
    if slow_pairs and preference_stage_limit() <= elapsed < HOSTED_STAGE_LIMIT:
        # A long boot can consume the probe reserve before the first
        # sample. Keep the quiet stage from the first miss in that case.
        if short_probe_window() or slow_pairs > 3:
            interval = HOSTED_STAGE_LIMIT
        else:
            interval = min(interval, 2 * HOSTED_STAGE_LIMIT)
    sleep_after_scan(finished, max(HOSTED_STAGE_LIMIT, interval - elapsed))


def pace_slow_pairs(ready, required, recovering, slow_pairs, started, *, isolating=False, finished=None):
    # Double stalls already pause and wait for UI recovery.
    if required == 1 or ready is None:
        return 0
    slow_pairs += 1
    if finished is None:
        finished = time.monotonic()
    # A fast pair resets slow_pairs. If the next pair breaks the streak,
    # keep the full quiet stage before probing the guest alone.
    if recovering and isolating and slow_pairs > 1 and short_probe_window():
        # The next sample launches only the guest. Apply its existing
        # cadence to near misses, keeping ordinary pair spacing for stalls.
        elapsed = finished - started
        if preference_stage_limit() <= elapsed <= 1.5 * preference_stage_limit():
            sleep_after_scan(finished, isolated_read_pause(1, elapsed))
            return slow_pairs
    if recovering:
        # A slow pair already spaces out requests. Keep one quiet stage
        # after it, but do not add a full probe budget to a near-timeout.
        interval = min(slow_pairs * HOSTED_STAGE_LIMIT, MAX_LATENCY)
        pace_recovery_sample(started, interval, slow_pairs=slow_pairs, finished=finished)
    return slow_pairs


def isolated_read_pause(misses, elapsed):
    if elapsed < HOSTED_STAGE_LIMIT and short_probe_window():
        limit = preference_stage_limit()
        if misses >= 10 and elapsed >= limit:
            # Track recovery across the whole subsecond range. Reserve
            # full stall spacing for reads taking a stage or longer.
            fraction = max(0, elapsed - limit) / (HOSTED_STAGE_LIMIT - limit)
            spacing = HOSTED_STAGE_LIMIT + fraction * (MAX_LATENCY - HOSTED_STAGE_LIMIT)
            # Sustained near misses need a quiet stage even as reads speed up.
            return max(HOSTED_STAGE_LIMIT, spacing - elapsed)
        # Charge read duration toward the one-second start spacing.
        start = 1.5 * limit
        if elapsed <= start:
            return max(HOSTED_STAGE_LIMIT - elapsed, 2 * elapsed - limit)
        if misses < 6:
            return HOSTED_STAGE_LIMIT
        fraction = (elapsed - start) / (HOSTED_STAGE_LIMIT - start)
        return HOSTED_STAGE_LIMIT * (1 + fraction)
    if misses < 3 or elapsed < preference_stage_limit():
        return HOSTED_STAGE_LIMIT
    return max(HOSTED_STAGE_LIMIT, MAX_LATENCY - elapsed)


def recovery_scan_ahead(misses):
    # Check for late first-boot services after six seconds instead of
    # fifteen during sustained guest stalls. Scans consume the quiet pause.
    return 3 * MAX_LATENCY if misses >= 3 and short_probe_window() else 0


def wait_for_preference_recovery(device, next_scan):
    # Avoid competing UI requests while guest process startup is slow.
    # This read is never credited toward the paired readiness streak.
    misses = 0
    while True:
        started = time.monotonic()
        read = sample("spawn", device, "defaults", "read", "-g")
        finished = time.monotonic()
        elapsed = finished - started
        pause = isolated_read_pause(misses + 1, elapsed)
        if read is not None and elapsed < preference_stage_limit():
            # After sustained misses, switching straight from a fast solo
            # read to two clients can stall both again. Match the paired
            # recovery cadence without counting this read as a pair.
            if misses >= 3 and short_probe_window() and os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
                pause = 2 * HOSTED_STAGE_LIMIT - elapsed
            return pause_between_probes(finished, next_scan, pause=pause)
        misses += 1
        scan_ahead = recovery_scan_ahead(misses)
        next_scan = pause_between_probes(finished, next_scan, pause=pause, scan_ahead=scan_ahead)


def wait_for_preflight(device, required):
    # Reuse one worker across samples. The single-probe path submits no work.
    with ThreadPoolExecutor(max_workers=1) as worker:
        return sample_preflight(device, required, worker)


def should_isolate_guest(slow_pairs, streak, required, *, was_isolating=False):
    # Double stalls reset slow_pairs and already have a UI recovery path.
    if not slow_pairs or os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") != "github-hosted":
        return False
    # In a short window, a single fast pair can be a transient lull.
    # If the streak breaks, check guest recovery before adding UI work.
    # A fast isolated read does not prove the guest can handle concurrent
    # UI work. Keep isolating after a failed pair until both recover.
    if (was_isolating or slow_pairs >= 3 or streak > 0) and short_probe_window():
        return True
    # Isolate a missed final confirmation or every third consecutive miss.
    return streak >= required or slow_pairs % 3 == 0


def sample_preflight(device, required, worker):
    # A first fast response after a stall can be transient.
    streak = 0
    needs_confirmation = False
    next_scan = None
    recovering = False
    isolating = False
    slow_pairs = 0
    # Only paired probes have a one-time boot surge window.
    surge_start = time.monotonic() if required > 1 else None
    while True:
        started = time.monotonic()
        ready = ready_to_write(device, started, worker) if required > 1 else responsive_appearance(device)
        if not ready:
            isolating = ready is not None and required > 1 and should_isolate_guest(
                slow_pairs + 1, streak, required, was_isolating=isolating
            )
            # Process scans submit no simulator work. Run them during the
            # quiet interval, keeping their cost out of the probe duration.
            finished = time.monotonic()
            next_scan = recover_preflight(device, surge_start, ready is None, next_scan)
            slow_pairs = pace_slow_pairs(ready, required, recovering, slow_pairs, started,
                                         isolating=isolating, finished=finished)
            # Two fast pairs can be a brief lull after either a double
            # timeout or repeated slow pairs. Confirm recovery before writing.
            needs_confirmation = needs_confirmation or ready is None or slow_pairs >= 2
            # A fast isolated read can be followed by another run of slow
            # pairs. Only a fast pair or a double stall resets the counter.
            if isolating:
                next_scan = wait_for_preference_recovery(device, next_scan)
            surge_start = None
            recovering = True
            streak = 0
            continue
        isolating = False
        slow_pairs = 0
        streak += 1
        if streak == required + int(needs_confirmation):
            # Charge the final probe to the first write and readback round.
            return started
        if recovering:
            # Back-to-back fast samples can fit in a brief lull after a stall.
            # Keep two stage slots between starts, including probe time.
            pace_recovery_sample(started, 2 * HOSTED_STAGE_LIMIT)


def confirm_readback(device, hosted):
    started = time.monotonic()
    if hosted and os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        # Give the slower guest spawn the quiet interval. A missed read
        # invalidates the round without submitting more CoreSimulator work.
        # Charge the trailing UI query to the same round as the read.
        return (responsive_preferences(device, started, hosted)
                and responsive_appearance(device)
                and time.monotonic() - started < MAX_LATENCY)
    return responsive_appearance(device) and responsive_preferences(device, started, hosted)


def wait_for_ui(device):
    hosted = os.environ.get("CAPGO_MAESTRO_IOS_KEEP_DAEMONS") == "0"
    required = 2 if hosted else 1
    started = wait_for_preflight(device, required)
    enable_reduce_motion(device)
    responsive = 1 if responsive_preferences(device, started, hosted) else 0
    wait_for_confirmations(device, hosted, required, responsive)


def wait_before_launch(device):
    # XCTest and app installation can outlast the initial readiness signal.
    # Check the existing setting without writing or launching the app.
    deprioritize_simulator_background_services(BACKGROUND_SERVICES | DRIVER_BACKGROUND_SERVICES)
    responsive = int(confirm_readback(device, True))
    wait_for_confirmations(device, True, 2, responsive)


def confirmation_pause(started, finished, recovering, responsive):
    # Keep two seconds between successful recovery confirmations.
    if not recovering or started is None or os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") != "github-hosted":
        return HOSTED_STAGE_LIMIT
    # In a short boot window a failed round has no streak to protect.
    # Preserve the quiet second and charge any process scan to it.
    if not responsive and short_probe_window():
        return HOSTED_STAGE_LIMIT
    return max(HOSTED_STAGE_LIMIT, 2 * HOSTED_STAGE_LIMIT - (finished - started))


def wait_for_confirmations(device, hosted, required, responsive):
    # Widgets can start after preflight. Charge the first scan to the
    # first failed round's pause, never to a successful confirmation.
    next_scan = time.monotonic() if hosted and os.environ.get("GITHUB_ACTIONS") == "true" else None
    recovering = not responsive
    misses = 0
    started = None
    while responsive < required:
        if hosted:
            finished = time.monotonic()
            pause = confirmation_pause(started, finished, recovering, responsive)
            if responsive:
                time.sleep(pause)
            else:
                misses += 1
                next_scan = pause_between_probes(finished, next_scan, pause=pause,
                                                 scan_ahead=recovery_scan_ahead(misses))
            started = time.monotonic()
        if confirm_readback(device, hosted):
            misses = 0
            responsive += 1
        else:
            responsive = 0
            recovering = True


def wait_for_boot(device):
    # First-boot services compete with SpringBoard well before bootstatus
    # returns. Scan while the same child runs under the outer boot deadline.
    hosted = os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted"
    # Preserve migration and service progress in the hosted bootstrap log
    # even when the supervisor expires before readiness sampling starts.
    output = None if hosted else subprocess.DEVNULL
    # During migration, avoid setting the same priorities on every tick.
    # A missing process drops out of the next snapshot. Readiness starts
    # with a fresh scan even if the simulator reused a process ID.
    previous = set()
    # Limit unified logging on the long-lived read-only monitor too.
    # Its progress stream and the simulator launch environment stay intact.
    with subprocess.Popen([*XCRUN_SIMCTL, "bootstatus", device], stdout=output,
                          env=probe_environment("bootstatus")) as child:
        while True:
            try:
                return child.wait(timeout=5 * MAX_LATENCY if hosted else None)
            except subprocess.TimeoutExpired:
                previous = deprioritize_simulator_background_services(previous=previous)


def scan_during_driver_startup():
    # Widgets can first appear after the final boot probe. Use the same
    # spacing as recovery scans, without blocking install or launch.
    if os.environ.get("CAPGO_IOS_RUNNER_ENVIRONMENT") == "github-hosted":
        time.sleep(5 * MAX_LATENCY)
        deprioritize_simulator_background_services(BACKGROUND_SERVICES | DRIVER_BACKGROUND_SERVICES)
        # Catch late background bursts at the same cadence during slow
        # installs. The supervisor stops this worker when the driver exits.
        for _ in range(4):
            time.sleep(5 * MAX_LATENCY)
            deprioritize_simulator_background_services(DRIVER_BACKGROUND_SERVICES)


if __name__ == "__main__":
    if sys.argv[1:] == ["--driver-scan"]:
        scan_during_driver_startup()
        sys.exit(0)
    boot = len(sys.argv) == 3 and sys.argv[1] == "--boot-status"
    before_launch = len(sys.argv) == 3 and sys.argv[1] == "--before-launch"
    if not (boot or before_launch) and len(sys.argv) != 2:
        sys.exit(INVALID_DEVICE)
    try:
        device_id = uuid.UUID(sys.argv[-1])
    except ValueError:
        sys.exit(INVALID_DEVICE)
    # UUID accepts alternative spellings. Only admit the hyphenated simctl
    # format and build both command paths from the parsed identifier.
    device = str(device_id).upper()
    if sys.argv[-1].upper() != device:
        sys.exit(INVALID_DEVICE)
    if boot:
        sys.exit(wait_for_boot(device))
    SIMCTL = probe_command()
    PROBE_LAUNCH_OPTIONS = probe_launch_options(SIMCTL)
    if before_launch:
        wait_before_launch(device)
    else:
        wait_for_ui(device)
