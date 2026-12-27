package covia.adapter.git;

import org.eclipse.jgit.lib.Config;
import org.eclipse.jgit.storage.file.FileBasedConfig;
import org.eclipse.jgit.util.FS;
import org.eclipse.jgit.util.SystemReader;

/**
 * JGit without the machine's own Git settings: it neither reads the system's
 * and the user's, nor runs {@code git} to find them, nor keeps a file of its
 * own in the user's home folder. It applies to the whole of this JGit, which the
 * module's class loader keeps to itself.
 */
final class IsolatedGit extends SystemReader {
	private final SystemReader system;

	private IsolatedGit(SystemReader system) {
		this.system = system;
	}

	static void install() {
		if (!(SystemReader.getInstance() instanceof IsolatedGit)) {
			SystemReader.setInstance(new IsolatedGit(SystemReader.getInstance()));
		}
	}

	private static FileBasedConfig none(Config parent, FS fs) {
		return new FileBasedConfig(parent, null, fs) {
			@Override public void load() { }
			@Override public void save() { }
			@Override public boolean isOutdated() { return false; }
		};
	}

	@Override public FileBasedConfig openUserConfig(Config parent, FS fs) { return none(parent, fs); }
	@Override public FileBasedConfig openSystemConfig(Config parent, FS fs) { return none(parent, fs); }
	@Override public FileBasedConfig openJGitConfig(Config parent, FS fs) { return none(parent, fs); }
	@Override public String getHostname() { return system.getHostname(); }
	@Override public String getProperty(String key) { return system.getProperty(key); }
	@Override public long getCurrentTime() { return system.getCurrentTime(); }
	@SuppressWarnings("deprecation")
	@Override public int getTimezone(long when) { return system.getTimezone(when); }

	/** No {@code GIT_…} variable reaches JGit: some redirect it to other folders. */
	@Override public String getenv(String name) {
		return name.startsWith("GIT_") ? null : system.getenv(name);
	}
}
