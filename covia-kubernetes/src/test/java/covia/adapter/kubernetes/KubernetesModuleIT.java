package covia.adapter.kubernetes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarFile;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Exercises the packaged module with only the venue jar as parent classpath. */
class KubernetesModuleIT {
	@TempDir Path temp;

	@Test
	void shadedModuleLoadsAndTalksToAClusterOutsideTheVenueClasspath() throws Exception {
		Path venueJar = Path.of(System.getProperty("covia.venue.jar"));
		Path moduleJar = Path.of(System.getProperty("covia.module.jar"));
		Assumptions.assumeTrue(Files.isRegularFile(venueJar), "venue executable is produced during the install phase");
		Assumptions.assumeTrue(Files.isRegularFile(moduleJar), "shaded Kubernetes module was not packaged");
		assertFalse(containsPrefix(moduleJar, "convex/core/"), "venue-provided convex-core must not be bundled");
		assertFalse(containsPrefix(moduleJar, "covia/venue/"), "venue implementation must not be bundled");
		assertFalse(containsPrefix(moduleJar, "org/slf4j/"), "logging must resolve from the venue");
		assertTrue(containsPrefix(moduleJar, "covia/adapter/kubernetes/"), "the adapter classes must be bundled");
		assertTrue(containsPrefix(moduleJar, "io/kubernetes/client/"), "the Kubernetes client must be bundled");
		for (String skill : KubernetesAdapter.SKILLS) {
			assertTrue(zipHasEntry(moduleJar, "adapters/kubernetes/skills/" + skill + ".json"), "the module's skill " + skill + " must be bundled");
		}
		assertEquals("covia.kubernetes", moduleName(moduleJar), "the jar names its Java module");
		Set<String> shared = packages(moduleJar);
		shared.retainAll(packages(venueJar));
		assertTrue(shared.isEmpty(), "covia.jar already ships these packages: " + shared);

		Path log = temp.resolve("module-smoke.log");
		String executable = System.getProperty("os.name", "").startsWith("Windows") ? "java.exe" : "java";
		List<String> command = List.of(
			Path.of(System.getProperty("java.home"), "bin", executable).toString(),
			"-cp", venueJar + java.io.File.pathSeparator + System.getProperty("covia.test.classes"),
			"covia.adapter.kubernetes.KubernetesModuleSmokeMain", moduleJar.toString());
		Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
		try {
			assertTrue(process.waitFor(Duration.ofSeconds(120).toMillis(), TimeUnit.MILLISECONDS), "module smoke process timed out");
			String output = Files.readString(log);
			assertEquals(0, process.exitValue(), output);
			assertTrue(output.contains("KUBERNETES_MODULE_SMOKE_OK"), output);
		} finally {
			if (process.isAlive()) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
		}
	}

	private static boolean containsPrefix(Path jar, String prefix) throws Exception {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			return zip.stream().anyMatch(entry -> entry.getName().startsWith(prefix));
		}
	}

	private static boolean zipHasEntry(Path jar, String name) throws Exception {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			return zip.getEntry(name) != null;
		}
	}

	private static String moduleName(Path jar) throws Exception {
		try (JarFile file = new JarFile(jar.toFile())) {
			return file.getManifest().getMainAttributes().getValue("Automatic-Module-Name");
		}
	}

	/** Packages holding classes in a jar, META-INF aside. */
	private static Set<String> packages(Path jar) throws Exception {
		try (ZipFile zip = new ZipFile(jar.toFile())) {
			return zip.stream().map(ZipEntry::getName)
				.filter(name -> name.endsWith(".class") && name.indexOf('/') > 0 && !name.startsWith("META-INF/"))
				.map(name -> name.substring(0, name.lastIndexOf('/')))
				.collect(Collectors.toCollection(TreeSet::new));
		}
	}
}
