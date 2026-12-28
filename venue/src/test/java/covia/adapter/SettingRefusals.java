package covia.adapter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.function.Supplier;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.lang.RT;
import covia.exception.ConfigurationException;

/** Checks that an adapter's refusal of its settings never repeats what was typed. */
public final class SettingRefusals {

	/** Text to put in a setting's name or value, which no refusal may hold. */
	public static final String TYPED = "xq7typed";

	private SettingRefusals() {}

	/**
	 * Configures a new adapter with each of {@code configs} in strict mode, and
	 * checks that it is refused by its path, with {@link #TYPED} in neither the
	 * refusal nor what caused it.
	 */
	public static void assertNothingTyped(Supplier<? extends AAdapter> adapter, ACell... configs) {
		for (ACell config : configs) {
			AMap<AString, ACell> settings = RT.ensureMap(config);
			AAdapter fresh = adapter.get();
			assertNothingTyped("adapters." + fresh.getName(), config, () -> fresh.configure(settings, true));
		}
	}

	/** As {@link #assertNothingTyped(Supplier, ACell...)}, for settings another call reads. */
	public static void assertNothingTyped(String path, ACell config, Runnable configure) {
		ConfigurationException refused = assertThrows(ConfigurationException.class, configure::run, config::toString);
		assertTrue(refused.getMessage().contains(path), () -> config + ": " + refused.getMessage());
		for (Throwable t = refused; t != null; t = t.getCause()) {
			String message = String.valueOf(t.getMessage());
			assertFalse(message.contains(TYPED), () -> config + ": " + message);
		}
	}
}
