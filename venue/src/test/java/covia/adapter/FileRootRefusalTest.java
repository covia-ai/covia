package covia.adapter;

import static covia.adapter.SettingRefusals.TYPED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import convex.core.data.ACell;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import covia.venue.Config;
import covia.venue.Engine;

/** The log says which root is skipped and why, never what was typed. Isolated because it captures the adapter's log. */
@Isolated
class FileRootRefusalTest {

	@Test void aSkippedRootIsNamedByItsPlace() {
		ACell[] unusable = {
			Strings.create("/" + TYPED + "/absent"), Strings.create(TYPED + "\0"), Maps.of(TYPED, TYPED),
			Maps.of("path", "/" + TYPED + "/absent", "dlfs", TYPED), Maps.of("dlfs", TYPED, "subpath", "../" + TYPED),
			Maps.of("dlfs", TYPED, "subpath", "/" + TYPED), Maps.of("temp", true, "path", TYPED + "\0"),
			CVMLong.ONE};
		Logger logger = (Logger) LoggerFactory.getLogger(FileAdapter.class);
		ListAppender<ILoggingEvent> captured = new ListAppender<>();
		captured.setContext(logger.getLoggerContext());
		Level level = logger.getLevel();
		boolean additive = logger.isAdditive();
		captured.start();
		logger.addAppender(captured);
		logger.setAdditive(false);
		logger.setLevel(Level.WARN);
		try {
			for (ACell root : unusable) {
				captured.list.clear();
				Engine engine = Engine.createTemp(Maps.of("file", Maps.of(Config.ROOTS, Maps.of(TYPED, root))));
				try {
					Engine.addDemoAssets(engine);
				} finally {
					engine.close();
				}
				assertEquals(1, captured.list.size(), root::toString);
				String message = captured.list.get(0).getFormattedMessage();
				assertTrue(message.contains("file.roots[1 of 1 by name]"), message);
				assertFalse(message.contains(TYPED), message);
			}
		} finally {
			logger.setLevel(level);
			logger.setAdditive(additive);
			logger.detachAppender(captured);
			captured.stop();
		}
	}
}
