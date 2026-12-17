package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import covia.adapter.AAdapter;
import covia.exception.ConfigurationException;
import covia.exception.InvalidInputException;
import covia.grid.Job;
import covia.grid.Status;

/**
 * End-to-end tests for venue module loading: a module jar is built AT TEST
 * RUNTIME (adapter class + service declaration + an asset JSON that exists
 * ONLY in the jar), declared in config, and must come up as an ordinary
 * adapter — registered, catalog-materialised, invocable.
 *
 * <p>A test that declares or loads a module takes a throwaway engine
 * (bespoke config), not the shared TestEngine — per the TestEngine
 * guidance.</p>
 */
public class ModuleLoaderTest {

	/** Builds a minimal module jar from the test classpath's compiled
	 *  ModuleTestAdapter, plus a service file and a jar-only resource. */
	private static Path buildModuleJar(Path dir) throws Exception {
		Path jar = dir.resolve("modtest-module.jar");
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
			String cls = "modtest/ModuleTestAdapter.class";
			jos.putNextEntry(new ZipEntry(cls));
			try (InputStream is = ModuleLoaderTest.class.getResourceAsStream("/" + cls)) {
				jos.write(is.readAllBytes());
			}
			jos.closeEntry();

			jos.putNextEntry(new ZipEntry("META-INF/services/covia.adapter.AAdapter"));
			jos.write("modtest.ModuleTestAdapter\n".getBytes(StandardCharsets.UTF_8));
			jos.closeEntry();

			// The adapter's asset JSON — deliberately NOT on the test
			// classpath, so it can only resolve through the module loader. It also
			// omits optional readOnly metadata to preserve older module compatibility.
			jos.putNextEntry(new ZipEntry("modtest/echo.json"));
			jos.write(("{\n"
				+ "\t\"name\": \"Modtest Echo\",\n"
				+ "\t\"description\": \"Echo operation from a module jar\",\n"
				+ "\t\"operation\": {\n"
				+ "\t\t\"adapter\": \"modtest\",\n"
				+ "\t\t\"input\": {}\n"
				+ "\t}\n"
				+ "}").getBytes(StandardCharsets.UTF_8));
			jos.closeEntry();
		}
		return jar;
	}

	private static Engine bootWith(ACell modulesEntry) throws Exception {
		return bootWith(modulesEntry, Maps.empty());
	}

	/** A venue with one module and the given {@code adapters.modtest} settings. */
	private static Engine bootWith(ACell modulesEntry, AMap<AString, ACell> modtest) throws Exception {
		AMap<AString, ACell> config = Maps.of(
			Config.MODULES, Vectors.of(modulesEntry),
			Config.ADAPTERS, Maps.of(Strings.create("modtest"), modtest),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true));
		Engine engine = Engine.createTemp(config);
		Engine.addDemoAssets(engine);
		return engine;
	}

	@Test
	public void testModuleLoadsAndServes(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootWith(Strings.create(jar.toString()), Maps.of("label", "configured"));
		try {
			// Registered, and defined by the module loader (child-first for
			// the non-shared modtest.* package)
			AAdapter adapter = engine.getAdapter("modtest");
			assertNotNull(adapter, "module adapter must register");
			assertTrue(adapter.getClass().getClassLoader() instanceof ModuleClassLoader,
				"module adapter must be defined by the module classloader, was: "
					+ adapter.getClass().getClassLoader());
			assertNull(engine.getRegisteredAdapter(modtest.ClasspathTestAdapter.NAME),
				"an adapter the venue's classpath declares does not come in with the module");
			assertTrue(adapter.getDescription().contains("configured"),
				"its adapters.modtest settings reach it as it registers");

			// Catalog materialised from a resource that exists ONLY in the jar
			RequestContext ctx = RequestContext.of(Strings.create("did:test:moduleloader"));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx),
				"module op must materialise into the catalog");

			// Invocable end-to-end like any other op
			Job job = engine.jobs().invokeOperation("v/ops/modtest/echo",
				Maps.of(Strings.create("value"), Strings.create("vroom")), ctx);
			ACell result = job.awaitResult(15000);
			assertEquals(Status.COMPLETE, job.getStatus(), String.valueOf(job.getErrorMessage()));
			assertEquals(Strings.create("vroom"), RT.getIn(result, "value"));
		} finally {
			engine.close();
		}
	}

	@Test
	public void testModuleAdapterCanBeSwitchedOff(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootWith(Strings.create(jar.toString()), Maps.of(Config.ENABLED, false));
		try {
			assertNull(engine.getAdapter("modtest"));
			assertTrue(engine.getDisabledAdapterNames().contains("modtest"), "disabled, like any adapter");
			assertTrue(engine.getModule("modtest-module").adapterNames().contains("modtest"));
		} finally {
			engine.close();
		}
	}

	@Test
	public void testSha256PinVerification(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		String goodHash = Blob.wrap(MessageDigest.getInstance("SHA-256")
			.digest(Files.readAllBytes(jar))).toHexString();

		// Correct pin loads
		Engine good = bootWith(Maps.of(
			Strings.create("path"), Strings.create(jar.toString()),
			Strings.create("sha256"), Strings.create(goodHash)));
		try {
			assertNotNull(good.getAdapter("modtest"));
		} finally {
			good.close();
		}

		// Wrong pin refuses to load, fail-fast at boot
		AMap<AString, ACell> badConfig = Maps.of(Config.MODULES, Vectors.of(Maps.of(
			Strings.create("path"), Strings.create(jar.toString()),
			Strings.create("sha256"), Strings.create("00".repeat(32)))));
		Engine bad = Engine.createTemp(badConfig);
		try {
			ConfigurationException e = assertThrows(ConfigurationException.class,
				() -> Engine.addDemoAssets(bad));
			assertFalse(e.getMessage().isBlank());
		} finally {
			bad.close();
		}
	}

	@Test
	public void testMissingJarFailsBoot(@TempDir Path dir) {
		AMap<AString, ACell> config = Maps.of(Config.MODULES,
			Vectors.of(Strings.create(dir.resolve("no-such-module.jar").toString())));
		Engine engine = Engine.createTemp(config);
		try {
			ConfigurationException e = assertThrows(ConfigurationException.class,
				() -> Engine.addDemoAssets(engine));
			assertTrue(e.getMessage().contains("no-such-module.jar"), e.getMessage());
		} finally {
			engine.close();
		}
	}

	@Test
	public void testRefusedModuleAdapterSettingLeavesItFailed(@TempDir Path dir) throws Exception {
		Engine engine = TestEngine.application().mount(AKeyPair.generate(), new Config(Maps.of(
			Config.MODULES, Vectors.of(Strings.create(buildModuleJar(dir).toString())),
			Config.ADAPTERS, Maps.of(Strings.create("modtest"), Maps.of("label", 42)))));
		try {
			engine.launch();
			assertTrue(engine.isStarted(), "the venue starts without it, as without any adapter");
			assertNull(engine.getAdapter("modtest"));
			assertEquals(modtest.ModuleTestAdapter.LABEL_NOT_STRING, engine.adapterFailure("modtest"),
				"enabled but failed, with the adapter's own reason");
		} finally {
			engine.close();
		}
	}

	/**
	 * A module whose adapter cannot register stops the launch after the
	 * built-ins have registered, and nothing of theirs is written: the start
	 * writes every adapter's assets and the catalog together, or none.
	 */
	@Test
	public void launchStoppedByAModuleWritesNoAdapterAssetsOrCatalog(@TempDir Path dir) throws Exception {
		Path jar = dir.resolve("brokenproof-module.jar");
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
			String cls = "modtest/BrokenProofAdapter.class";
			jos.putNextEntry(new ZipEntry(cls));
			try (InputStream is = ModuleLoaderTest.class.getResourceAsStream("/" + cls)) {
				jos.write(is.readAllBytes());
			}
			jos.closeEntry();
			jos.putNextEntry(new ZipEntry("META-INF/services/covia.adapter.AAdapter"));
			jos.write("modtest.BrokenProofAdapter\n".getBytes(StandardCharsets.UTF_8));
			jos.closeEntry();
		}
		Engine engine = TestEngine.application().mount(AKeyPair.generate(), new Config(Maps.of(
			Config.MODULES, Vectors.of(Strings.create(jar.toString())))));
		try {
			assertThrows(ConfigurationException.class, engine::launch);
			convex.core.data.Hash echo = RT.ensureMap(convex.core.util.JSON.parse(
				convex.core.util.Utils.readResourceAsAString("/asset-examples/echoop.json"))).getHash();
			assertNull(engine.getVenueState().assets().get(echo), "no built-in's assets are written");
			User venue = engine.getVenueState().users().user(engine.getDIDString());
			assertNull(venue.resolve(covia.adapter.CoviaAdapter.venueGlobals(
				covia.lattice.CoviaPath.parse("v/test/ops/echo"))).cursor().getOrDefault(null),
				"nor any catalog entry");
		} finally {
			engine.close();
		}
	}

	/** A module jar holding only the test-classpath VersionedTestAdapter, named "test". */
	private static Path buildVersionedTestModuleJar(Path dir) throws Exception {
		Path jar = dir.resolve("versioned-test-module.jar");
		try (JarOutputStream jos = new JarOutputStream(Files.newOutputStream(jar))) {
			String cls = "modtest/VersionedTestAdapter.class";
			jos.putNextEntry(new ZipEntry(cls));
			try (InputStream is = ModuleLoaderTest.class.getResourceAsStream("/" + cls)) {
				jos.write(is.readAllBytes());
			}
			jos.closeEntry();
			jos.putNextEntry(new ZipEntry("META-INF/services/covia.adapter.AAdapter"));
			jos.write("modtest.VersionedTestAdapter\n".getBytes(StandardCharsets.UTF_8));
			jos.closeEntry();
		}
		return jar;
	}

	/**
	 * A module replacing the built-in test adapter migrates its state at launch.
	 * On later start-ups over that newer state the replaced built-in never
	 * registers, on either path, {@code launch()} or {@code start()} with the
	 * default adapters installed after, so it cannot refuse the module's state;
	 * without the module, it does. Each start-up is one of these cases; that
	 * the migrated state itself survives a restart is not re-checked here.
	 */
	@Test
	public void testModuleReplacingBuiltInMigratesAcrossRestarts() throws Exception {
		AMap<AString, ACell> withModule = Maps.of(Config.MODULES, Vectors.of(Strings.create(
			buildVersionedTestModuleJar(TestTemp.dir("module-migration-jar")).toString())));
		AKeyPair key = AKeyPair.generate();
		String record = "users/did:test:versioned-scratch";
		long builtIn = new covia.adapter.TestAdapter().stateVersion();
		AMap<AString, ACell> migrated = Maps.of("scratch", "kept", "migrated", builtIn + 1);
		try (EtchStore store = TestTemp.etch("module-migration")) {
			Engine built = TestEngine.application(store).mount(key, Maps.empty()).launch();
			try {
				assertEquals(builtIn, built.getVenueState().adapterVersion("test"));
				built.adapterState("test").write(record + "/scratch", Strings.create("kept"));
				built.flush();
			} finally {
				built.close();
			}

			Engine upgraded = TestEngine.application(store).mount(key, withModule).launch();
			try {
				assertTrue(upgraded.getAdapter("test").getClass().getClassLoader() instanceof ModuleClassLoader);
				assertEquals(builtIn + 1, upgraded.getVenueState().adapterVersion("test"));
				assertEquals(migrated, upgraded.adapterState("test").read(record));
				upgraded.flush();
			} finally {
				upgraded.close();
			}

			// launch() meeting state newer than the built-in's: it would refuse it if it registered
			Engine restarted = TestEngine.application(store).mount(key, withModule).launch();
			try {
				assertTrue(restarted.getAdapter("test").getClass().getClassLoader() instanceof ModuleClassLoader);
				assertEquals(builtIn + 1, restarted.getVenueState().adapterVersion("test"));
			} finally {
				restarted.close();
			}
			// start() with the default adapters installed after, meeting the same state
			Engine legacy = TestEngine.application(store).mount(key, withModule).start();
			try {
				Engine.installDefaultAdapters(legacy);
				assertTrue(legacy.getAdapter("test").getClass().getClassLoader() instanceof ModuleClassLoader);
			} finally {
				legacy.close();
			}

			ACell before = store.getRootData();
			Engine refused = TestEngine.application(store).mount(key, Maps.empty());
			try {
				UnsupportedVersionException e = assertThrows(UnsupportedVersionException.class, refused::launch);
				assertEquals("test", e.adapter());
				assertEquals(builtIn + 1, e.stored());
				assertEquals(builtIn, e.supported());
			} finally {
				refused.close();
			}
			assertEquals(before, store.getRootData(), "the refused start left the store untouched");
		}
	}

	// ========== Runtime module lifecycle (v/ops/venue/module/*) ==========

	private static Engine bootDynamic(Path dir, boolean anyPath) {
		return bootDynamic(dir, anyPath, Maps.empty());
	}

	/** A venue that loads modules at runtime, with the given {@code adapters.modtest} settings. */
	private static Engine bootDynamic(Path dir, boolean anyPath, AMap<AString, ACell> modtest) {
		AMap<AString, ACell> dyn = Maps.of(
			Config.ENABLED, true,
			Strings.create("dir"), Strings.create(dir.toString()));
		if (anyPath) dyn = dyn.assoc(Strings.create("anyPath"), CVMBool.TRUE);
		Engine engine = Engine.createTemp(Maps.of(Config.DYNAMIC_MODULES, dyn,
			Config.ADAPTERS, Maps.of(Strings.create("modtest"), modtest),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true)));
		Engine.addDemoAssets(engine);
		return engine;
	}

	/** Sets {@code adapters.modtest.label} on the running venue. */
	private static void configure(Engine engine, String label) throws Exception {
		asVenue(engine, "v/ops/venue/adapter/configure", Maps.of(
			Strings.create("name"), Strings.create("modtest"),
			Strings.create("config"), Maps.of("label", label)));
	}

	private static ACell asVenue(Engine engine, String op, AMap<AString, ACell> input) throws Exception {
		return engine.jobs().invokeInternal(op, input, engine.venueContext())
			.get(15, TimeUnit.SECONDS);
	}

	private static Throwable rootCause(ExecutionException e) {
		Throwable t = e.getCause();
		while (t instanceof CompletionException && t.getCause() != null && t.getCause() != t) t = t.getCause();
		return t;
	}

	@Test
	public void testRuntimeLoadAndUnloadViaOps(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Path overrideJar = dir.resolve("override-module.jar");
		Files.copy(jar, overrideJar);
		Engine engine = bootDynamic(dir, false, Maps.of("label", "runtime"));
		try {
			RequestContext ctx = RequestContext.of(Strings.create("did:test:runtimeload"));
			assertNull(engine.getAdapter("modtest"));
			assertNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx));

			// Load by jar NAME inside the staging directory
			ACell loaded = asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(jar.getFileName().toString())));
			assertEquals(Strings.create("modtest-module"), RT.getIn(loaded, "name"));
			AAdapter adapter = engine.getAdapter("modtest");
			assertNotNull(adapter, "module adapter must register at runtime");
			assertTrue(adapter.getDescription().contains("runtime"), "adapters.modtest reaches the adapter");
			assertNotNull(engine.getModule("modtest-module"));
			assertEquals("modtest-module", engine.moduleOf("modtest").name());

			// Catalog + introspection published incrementally into the LIVE venue
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx));
			ACell info = engine.resolvePath(Strings.create("v/info/adapters/modtest"), engine.venueContext());
			assertNotNull(info);
			assertEquals(Strings.create("modtest-module"), RT.getIn(info, "module"));
			ACell modInfo = engine.resolvePath(Strings.create("v/info/modules/modtest-module"), engine.venueContext());
			assertNotNull(modInfo);
			assertEquals(Strings.create("modtest"), RT.getIn(modInfo, "adapters", 0));

			// Invocable end-to-end
			Job job = engine.jobs().invokeOperation("v/ops/modtest/echo",
				Maps.of(Strings.create("value"), Strings.create("hot")), ctx);
			assertEquals(Strings.create("hot"), RT.getIn(job.awaitResult(15000), "value"));

			// Loading the same module again is an operator-directed replacement,
			// which takes the adapter's settings as they stand.
			configure(engine, "replacement");
			asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(jar.getFileName().toString())));
			AAdapter replacement = engine.getAdapter("modtest");
			assertNotSame(adapter, replacement);
			assertTrue(replacement.getDescription().contains("replacement"));

			// A differently named module may overwrite the same adapter name too.
			configure(engine, "override");
			asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(overrideJar.getFileName().toString())));
			AAdapter override = engine.getAdapter("modtest");
			assertNotSame(replacement, override);
			assertTrue(override.getDescription().contains("override"));

			// Unloading the shadowed module does not remove the newer live adapter.
			ACell unloaded = asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("modtest-module")));
			assertEquals(CVMBool.TRUE, RT.getIn(unloaded, "unloaded"));
			assertSame(override, engine.getAdapter("modtest"));
			assertNull(engine.getModule("modtest-module"));

			// Unloading the current provider removes dispatch but retains metadata.
			asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("override-module")));
			assertNull(engine.getAdapter("modtest"));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx),
				"catalog metadata remains after the adapter is unloaded");
			assertNull(engine.resolvePath(Strings.create("v/info/adapters/modtest"), engine.venueContext()));
			assertNull(engine.resolvePath(Strings.create("v/info/modules/modtest-module"), engine.venueContext()));

			// And it can come back (fresh loader, fresh instance)
			asVenue(engine, "v/ops/venue/module/load",
				Maps.of(Strings.create("module"), Strings.create(jar.getFileName().toString())));
			assertNotNull(engine.getAdapter("modtest"));
			assertNotSame(override, engine.getAdapter("modtest"));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx));
		} finally {
			engine.close();
		}
	}

	@Test
	public void testRuntimeLoadDisabledByDefault(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = TestEngine.ENGINE;
		ExecutionException e = assertThrows(ExecutionException.class,
			() -> asVenue(engine, "v/ops/venue/module/load",
				Maps.of(Strings.create("module"), Strings.create(jar.toString()))));
		assertTrue(rootCause(e).getMessage().contains("dynamicModules.enabled"), rootCause(e).getMessage());
		assertNull(engine.getAdapter("modtest"));
		// Unload is gated by the same switch
		e = assertThrows(ExecutionException.class,
			() -> asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("whatever"))));
		assertTrue(rootCause(e).getMessage().contains("dynamicModules.enabled"), rootCause(e).getMessage());
	}

	@Test
	public void testRuntimeLoadPathPolicy(@TempDir Path staging, @TempDir Path elsewhere) throws Exception {
		Path outsideJar = buildModuleJar(elsewhere);

		// Default policy: staging directory only
		Engine strict = bootDynamic(staging, false);
		try {
			for (String bad : new String[] {
					outsideJar.toString(),                                            // absolute path
					"../" + elsewhere.getFileName() + "/" + outsideJar.getFileName(), // traversal
					"no-such.jar" }) {                                                // missing
				ExecutionException e = assertThrows(ExecutionException.class,
					() -> asVenue(strict, "v/ops/venue/module/load",
						Maps.of(Strings.create("module"), Strings.create(bad))), bad);
				assertInstanceOf(InvalidInputException.class, rootCause(e), bad + ": " + rootCause(e));
				assertNull(strict.getAdapter("modtest"), bad);
			}
			// A relative sub-path inside the staging dir is fine
			Files.createDirectories(staging.resolve("sub"));
			Path subJar = buildModuleJar(staging.resolve("sub"));
			asVenue(strict, "v/ops/venue/module/load",
				Maps.of(Strings.create("module"), Strings.create("sub/" + subJar.getFileName())));
			assertNotNull(strict.getAdapter("modtest"));
		} finally {
			strict.close();
		}

		// anyPath: absolute paths anywhere are accepted
		Engine open = bootDynamic(staging, true);
		try {
			ACell loaded = asVenue(open, "v/ops/venue/module/load",
				Maps.of(Strings.create("module"), Strings.create(outsideJar.toString())));
			assertEquals(Strings.create(outsideJar.toString()), RT.getIn(loaded, "path"));
			assertNotNull(open.getAdapter("modtest"));
		} finally {
			open.close();
		}
	}

	@Test
	public void testRuntimeSha256PinAndRollback(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootDynamic(dir, false);
		try {
			ExecutionException e = assertThrows(ExecutionException.class,
				() -> asVenue(engine, "v/ops/venue/module/load", Maps.of(
					Strings.create("module"), Strings.create(jar.getFileName().toString()),
					Strings.create("sha256"), Strings.create("00".repeat(32)))));
			assertInstanceOf(InvalidInputException.class, rootCause(e), "the pin is the caller's");
			assertFalse(rootCause(e).getMessage().isBlank());
			assertNull(engine.getAdapter("modtest"));
			assertNull(engine.getModule("modtest-module"));

			String goodHash = Blob.wrap(MessageDigest.getInstance("SHA-256")
				.digest(Files.readAllBytes(jar))).toHexString();
			ACell loaded = asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(jar.getFileName().toString()),
				Strings.create("sha256"), Strings.create(goodHash)));
			assertEquals(Strings.create(goodHash), RT.getIn(loaded, "sha256"));
		} finally {
			engine.close();
		}
	}

	@Test
	public void testRuntimeLoadRefusedSettingIsAConfigurationError(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootDynamic(dir, false, Maps.of("label", 42));
		try {
			ExecutionException e = assertThrows(ExecutionException.class,
				() -> asVenue(engine, "v/ops/venue/module/load", Maps.of(
					Strings.create("module"), Strings.create(jar.getFileName().toString()))));
			assertInstanceOf(ConfigurationException.class, rootCause(e), String.valueOf(rootCause(e)));
			assertEquals(modtest.ModuleTestAdapter.LABEL_NOT_STRING, rootCause(e).getMessage(),
				"the adapter's own refusal reaches the caller unchanged");
			assertNull(engine.getAdapter("modtest"));
			assertNull(engine.getModule("modtest-module"), "nothing of the module is left loaded");
		} finally {
			engine.close();
		}
	}

	@Test
	public void testBootModuleCanBeUnloadedAtRuntime(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		AMap<AString, ACell> config = Maps.of(
			Config.MODULES, Vectors.of(Strings.create(jar.toString())),
			Config.DYNAMIC_MODULES, Maps.of(Config.ENABLED, true,
				Strings.create("dir"), Strings.create(dir.toString())),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true));
		Engine engine = Engine.createTemp(config);
		Engine.addDemoAssets(engine);
		try {
			RequestContext ctx = RequestContext.of(Strings.create("did:test:bootunload"));
			assertNotNull(engine.getAdapter("modtest"));
			assertNotNull(engine.resolvePath(Strings.create("v/info/modules/modtest-module"), engine.venueContext()),
				"boot snapshot lists loaded modules");
			// The admin listing shows the module and its adapter's owner
			ACell listing = asVenue(engine, "v/ops/venue/adapters", Maps.empty());
			assertEquals(Strings.create("modtest-module"), RT.getIn(listing, "modules", 0, "name"));

			asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("modtest-module")));
			assertNull(engine.getAdapter("modtest"));
			assertNotNull(engine.resolveAsset(Strings.create("v/ops/modtest/echo"), ctx),
				"unloading leaves catalog metadata for possible later replacement");
			assertTrue(engine.getModules().isEmpty());
		} finally {
			engine.close();
		}
	}

	/**
	 * An adapter the venue's own classpath declares as a service, as an
	 * embedder's adapter jars do, is never a module's: loading a module at
	 * runtime neither registers nor replaces it, the module's records name only
	 * the adapters its jar declares, and unloading the module leaves it running.
	 */
	@Test
	public void testModuleClaimsOnlyItsOwnAdapters(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootDynamic(dir, false);
		try {
			String embeddedName = modtest.ClasspathTestAdapter.NAME;
			AAdapter embedded = new modtest.ClasspathTestAdapter();
			engine.registerAdapter(embedded);

			asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(jar.getFileName().toString())));
			assertNotNull(engine.getAdapter("modtest"));
			assertSame(embedded, engine.getAdapter(embeddedName), "loading the module leaves it as it was");
			assertNull(engine.moduleOf(embeddedName));
			assertEquals(java.util.List.of("modtest"), engine.getModule("modtest-module").adapterNames());
			ACell modInfo = engine.resolvePath(Strings.create("v/info/modules/modtest-module"), engine.venueContext());
			assertEquals(Vectors.of(Strings.create("modtest")), RT.getIn(modInfo, "adapters"));
			ACell info = engine.resolvePath(Strings.create("v/info/adapters/" + embeddedName), engine.venueContext());
			assertNotNull(info);
			assertNull(RT.getIn(info, "module"), "no module owns it");

			asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("modtest-module")));
			assertNull(engine.getAdapter("modtest"));
			assertSame(embedded, engine.getAdapter(embeddedName), "unloading the module leaves it running");
		} finally {
			engine.close();
		}
	}

	/**
	 * A module owns an adapter it registered, not a name: one an embedder
	 * registers in its place under the same name is not the module's, and
	 * unloading the module leaves it running.
	 */
	@Test
	public void testAdapterRegisteredOverAModulesIsNotTheModules(@TempDir Path dir) throws Exception {
		Path jar = buildModuleJar(dir);
		Engine engine = bootDynamic(dir, false);
		try {
			asVenue(engine, "v/ops/venue/module/load", Maps.of(
				Strings.create("module"), Strings.create(jar.getFileName().toString())));
			assertEquals("modtest-module", engine.moduleOf("modtest").name());

			AAdapter embedded = new modtest.ClasspathTestAdapter() {
				@Override public String getName() { return "modtest"; }
			};
			engine.registerAdapter(embedded);
			assertSame(embedded, engine.getAdapter("modtest"));
			assertNull(engine.moduleOf("modtest"));
			ACell info = engine.resolvePath(Strings.create("v/info/adapters/modtest"), engine.venueContext());
			assertNotNull(info);
			assertNull(RT.getIn(info, "module"), "no module owns it");

			asVenue(engine, "v/ops/venue/module/unload",
				Maps.of(Strings.create("name"), Strings.create("modtest-module")));
			assertSame(embedded, engine.getAdapter("modtest"), "unloading the module leaves it running");
		} finally {
			engine.close();
		}
	}
}
