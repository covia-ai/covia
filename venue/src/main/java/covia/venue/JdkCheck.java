package covia.venue;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * What the operator of a venue should hear at startup about the JDK it runs
 * on: that it is older than the one Covia recommends, and its known faults.
 * The venue starts all the same. An application that embeds a venue
 * can turn this off with {@link #skip()}.
 */
public final class JdkCheck {

	private static final Logger log = LoggerFactory.getLogger(JdkCheck.class);

	/** The first Java version Covia recommends and is tested on. */
	static final int RECOMMENDED = 25;

	/** A JDK older than {@link #RECOMMENDED}: it runs, without the upkeep the recommended one gets. */
	static final String OLDER_THAN_RECOMMENDED =
		"JDK %s is older than Java 25, which Covia recommends and is tested on. The venue runs, but earlier versions "
		+ "are not maintained, and on Java 21 to 23 a busy venue can stall";

	/** JDK-8370887: on JDK 25 before 25.0.3, virtual-thread and CompletableFuture timeouts can fire tens of seconds late. */
	static final String LATE_TIMEOUTS =
		"JDK %s has JDK-8370887: timeouts can fire tens of seconds late; it is fixed in 25.0.3";

	/** CVE-2026-114938 ("java4shell"): the x64 Base64 decoder of JDK 17 and later can write past its buffer. */
	static final String BASE64_OVERFLOW =
		"JDK %s may have CVE-2026-114938 (java4shell): on an x64 processor with AVX-512 VBMI, Base64 input can run code in the venue. "
		+ "Run the venue on JDK 21.0.13.1, 25.0.5.1 or 27.0.1.1, or a later update of one of them; until then, start Java with "
		+ JdkCheck.NO_BASE64_INTRINSICS;

	/** Turns off the code that {@link #BASE64_OVERFLOW} is about. */
	static final String NO_BASE64_INTRINSICS = "-XX:-UseBASE64Intrinsics";

	/** The first release of each JDK with CVE-2026-114938 fixed; one not listed, before 28, has no fixed release. */
	private static final Map<Integer, Runtime.Version> BASE64_FIXED = Map.of(
		21, Runtime.Version.parse("21.0.13.1"),
		25, Runtime.Version.parse("25.0.5.1"),
		27, Runtime.Version.parse("27.0.1.1"));

	/** Whether this process has logged its JDK's faults, or is not to. */
	static final AtomicBoolean DONE = new AtomicBoolean();

	private JdkCheck() {}

	/**
	 * Turns off these warnings for the whole process. For an application that
	 * embeds a venue and does not want them in its own log; call it before the
	 * first venue starts.
	 */
	public static void skip() {
		DONE.set(true);
	}

	/** Logs each line about the running JDK as a warning, once per process however many venues it runs. */
	static void warnOnce() {
		if (!DONE.compareAndSet(false, true)) return;
		faults(Runtime.version(), System.getProperty("os.arch"), jvmArgs()).forEach(log::warn);
	}

	/** The JVM's arguments; none where an embedder's trimmed runtime leaves out the module that tells them. */
	private static List<String> jvmArgs() {
		return ModuleLayer.boot().findModule("java.management").isPresent()
			? ManagementFactory.getRuntimeMXBean().getInputArguments() : List.of();
	}

	/**
	 * @param jdk The JDK's version
	 * @param arch Its {@code os.arch}
	 * @param jvmArgs The arguments the JVM was started with
	 * @return a line if the JDK is older than recommended and one for each known fault; none for a recommended JDK without one
	 */
	static List<String> faults(Runtime.Version jdk, String arch, List<String> jvmArgs) {
		List<String> faults = new ArrayList<>();
		if (jdk.feature() < RECOMMENDED) faults.add(OLDER_THAN_RECOMMENDED.formatted(jdk));
		if (jdk.feature() == 25 && jdk.update() < 3) faults.add(LATE_TIMEOUTS.formatted(jdk));
		boolean x64 = arch.equals("amd64") || arch.equals("x86_64");
		if (x64 && !hasBase64Fix(jdk) && !jvmArgs.contains(NO_BASE64_INTRINSICS)) faults.add(BASE64_OVERFLOW.formatted(jdk));
		return faults;
	}

	private static boolean hasBase64Fix(Runtime.Version jdk) {
		if (jdk.feature() >= 28) return true;
		Runtime.Version fixed = BASE64_FIXED.get(jdk.feature());
		return fixed != null && jdk.compareToIgnoreOptional(fixed) >= 0;
	}
}
