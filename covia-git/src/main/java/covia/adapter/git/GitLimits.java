package covia.adapter.git;

import java.util.Set;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Strings;
import convex.core.data.prim.CVMLong;
import covia.exception.ConfigurationException;
import covia.utils.SettingPaths;

/**
 * What one operation, and one user's repositories, may use: the settings under
 * {@code adapters.git.limits}. Agents choose what goes into a repository, so
 * these apply to local content as much as to anything fetched.
 *
 * @param depth folders in a path
 * @param fileBytes bytes in one file written, read or merged
 * @param changes files changed by one commit
 * @param commitBytes bytes in all the files one commit writes
 * @param entries files and folders visited by one operation
 * @param millis time for a comparison, a merge or a walk through history
 * @param outputChars characters of comparison text returned
 * @param repositoryBytes stored bytes of one lattice repository
 * @param userBytes stored bytes of all of a user's lattice repositories
 */
record GitLimits(long depth, long fileBytes, long changes, long commitBytes, long entries,
		long millis, long outputChars, long repositoryBytes, long userBytes) {

	static final GitLimits DEFAULT = new GitLimits(100, 25L << 20, 10_000, 100L << 20, 100_000,
		5_000, 200_000, 500L << 20, 2L << 30);

	private static final AString K_DEPTH = Strings.intern("depth");
	private static final AString K_FILE_BYTES = Strings.intern("fileBytes");
	private static final AString K_CHANGES = Strings.intern("changes");
	private static final AString K_COMMIT_BYTES = Strings.intern("commitBytes");
	private static final AString K_ENTRIES = Strings.intern("entries");
	private static final AString K_MILLIS = Strings.intern("timeMs");
	private static final AString K_OUTPUT_CHARS = Strings.intern("outputChars");
	private static final AString K_REPOSITORY_BYTES = Strings.intern("repositoryBytes");
	private static final AString K_USER_BYTES = Strings.intern("userBytes");

	private static final Set<AString> SETTINGS = Set.of(K_DEPTH, K_FILE_BYTES, K_CHANGES, K_COMMIT_BYTES,
		K_ENTRIES, K_MILLIS, K_OUTPUT_CHARS, K_REPOSITORY_BYTES, K_USER_BYTES);

	/** The path of these settings, for refusals. */
	static final String PATH = "adapters.git.limits";

	/** Refusal of limits that are not a map. */
	static final String NOT_A_MAP = PATH + " must be an object of limits";

	/** Refusal of one limit: its path, then the most it may be. */
	static final String BAD_LIMIT = "%s must be a whole number from 1 to %d";

	/** The most folders a path may have: deeper trees risk the stack of the code that walks them. */
	static final long MAX_DEPTH = 1_000;

	/** The largest file: JGit and the venue hold one whole in memory. */
	static final long MAX_FILE_BYTES = 1L << 30;

	/** The limits {@code configured} gives, each absent one at its default. */
	@SuppressWarnings("unchecked")
	static GitLimits of(ACell configured, boolean strict) {
		if (configured == null) return DEFAULT;
		if (!(configured instanceof AMap<?, ?>)) throw new ConfigurationException(NOT_A_MAP);
		AMap<AString, ACell> map = (AMap<AString, ACell>) configured;
		if (strict) {
			String unknown = SettingPaths.unknown(PATH, map, SETTINGS);
			if (unknown != null) throw new ConfigurationException(unknown);
		}
		return new GitLimits(
			limit(map, K_DEPTH, DEFAULT.depth, MAX_DEPTH),
			limit(map, K_FILE_BYTES, DEFAULT.fileBytes, MAX_FILE_BYTES),
			limit(map, K_CHANGES, DEFAULT.changes, Integer.MAX_VALUE),
			limit(map, K_COMMIT_BYTES, DEFAULT.commitBytes, MAX_FILE_BYTES),
			limit(map, K_ENTRIES, DEFAULT.entries, Integer.MAX_VALUE),
			limit(map, K_MILLIS, DEFAULT.millis, Integer.MAX_VALUE),
			limit(map, K_OUTPUT_CHARS, DEFAULT.outputChars, Integer.MAX_VALUE),
			limit(map, K_REPOSITORY_BYTES, DEFAULT.repositoryBytes, Long.MAX_VALUE),
			limit(map, K_USER_BYTES, DEFAULT.userBytes, Long.MAX_VALUE));
	}

	private static long limit(AMap<AString, ACell> map, AString key, long absent, long most) {
		ACell value = map.get(key);
		if (value == null) return absent;
		if (!(value instanceof CVMLong n) || n.longValue() < 1 || n.longValue() > most) {
			throw new ConfigurationException(BAD_LIMIT.formatted(PATH + "." + key, most));
		}
		return n.longValue();
	}
}
