package covia.venue;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.etch.EtchStore;
import covia.venue.server.VenueServer;

/**
 * A venue says what its store file is, not what the {@code etch} settings ask
 * for: the two differ when encryption is configured for a store created without it.
 */
@Isolated // changes VenueServer's logger
class StoreEncryptionTest {

	private static final String KEY = "0102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f20";
	private static final AMap<AString, ACell> CIPHER = Maps.of("version", 3, "cipher", "aes-256-ctr", "encryptIndex", true);
	private static final AMap<AString, ACell> ENCRYPTED = CIPHER.assoc(Strings.create("key"),
		Strings.create(KEY));

	@Test void aStoreCreatedEncryptedIsReportedSo() throws Exception {
		File file = TestTemp.etchFile("encrypted");
		check(launch(file, ENCRYPTED), true, 0);
		check(launch(file, ENCRYPTED), true, 0);
	}

	@Test void encryptionConfiguredForAPlainStoreIsReportedMissingAtEachStart() throws Exception {
		File file = TestTemp.etchFile("plain");
		check(launch(file, null), false, 0);
		check(launch(file, ENCRYPTED), false, 1);
		check(launch(file, ENCRYPTED), false, 1);
		// Nor does a start-up collection encrypt it
		check(launch(file, ENCRYPTED.assoc(Strings.create("gc"), Maps.of("onStart", true))), false, 1);
	}

	@Test void anAdoptedStoreIsReportedAsItIs() throws Exception {
		byte[] key = Blob.fromHex(KEY).getBytes();
		File encrypted = TestTemp.etchFile("adopted");
		check(() -> VenueServer.launch(config(null, null), EtchStore.create(encrypted,
			new Config(Maps.of(Config.ETCH, CIPHER)).getEtchConfig(hint -> key))), true, 0);
		File plain = TestTemp.etchFile("adopted-plain");
		check(() -> VenueServer.launch(config(null, ENCRYPTED), EtchStore.create(plain)), false, 1);
	}

	@Test void aMemoryStoreIsNotEncrypted() throws Exception {
		check(() -> VenueServer.launch(config("memory", null)), false, 0);
	}

	private interface Launch {
		VenueServer launch() throws Exception;
	}

	private static Launch launch(File file, AMap<AString, ACell> etch) {
		return () -> VenueServer.launch(config(file.getAbsolutePath().replace('\\', '/'), etch));
	}

	private static AMap<AString, ACell> config(String store, AMap<AString, ACell> etch) {
		AMap<AString, ACell> config = Maps.of(Config.PORT, 0, Config.SEED, "5f".repeat(32));
		if (store != null) config = config.assoc(Config.STORE, Strings.create(store));
		return (etch != null) ? config.assoc(Config.ETCH, etch) : config;
	}

	/** Launches a venue, then checks what it reports and how often it warned. */
	private static void check(Launch launch, boolean encrypted, int warnings) throws Exception {
		Logger logger = (Logger) LoggerFactory.getLogger(VenueServer.class);
		ListAppender<ILoggingEvent> captured = new ListAppender<>();
		Level level = logger.getLevel();
		boolean additive = logger.isAdditive();
		captured.start();
		logger.addAppender(captured);
		logger.setAdditive(false);
		logger.setLevel(Level.WARN);
		try {
			VenueServer server = launch.launch();
			try {
				ACell shown = server.getEngine().jobs().invokeInternal("v/ops/venue/show-config", Maps.empty(),
					server.getEngine().venueContext()).get(5, TimeUnit.SECONDS);
				assertEquals(CVMBool.of(encrypted), RT.getIn(shown, "storage", "stateEncrypted"));
			} finally {
				server.close();
			}
		} finally {
			logger.setLevel(level);
			logger.setAdditive(additive);
			logger.detachAppender(captured);
			captured.stop();
		}
		assertEquals(warnings, captured.list.stream()
			.filter(event -> VenueServer.STORE_NOT_ENCRYPTED.equals(event.getMessage())).count());
	}
}
