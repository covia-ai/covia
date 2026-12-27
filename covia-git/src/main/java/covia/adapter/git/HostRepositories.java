package covia.adapter.git;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.regex.Pattern;

import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;

import covia.exception.ForbiddenException;
import covia.exception.InvalidInputException;

/**
 * Ordinary repositories on the venue's disk, opened to read. Git follows
 * several kinds of reference out of a repository's folder, so one that has any
 * is refused: reading it could show files its root never shared.
 */
final class HostRepositories {
	private HostRepositories() {}

	/** Refusal of a folder that holds no Git repository. */
	static final String NOT_A_REPOSITORY = "This folder is not a Git repository";

	/** Refusal of a {@code .git} that is not a folder. */
	static final String GIT_ELSEWHERE = "This repository's .git is a link or a file pointing elsewhere, "
		+ "so it cannot be read here. A clone of it can";

	/** Refusal of a repository that uses another's objects or settings. */
	static final String SHARES_ANOTHER = "This repository uses files of another repository, "
		+ "so it cannot be read here. A full clone of it can";

	/** Refusal of a repository with a link among Git's own files. */
	static final String HAS_LINK = "This repository's Git folder contains a link, so it cannot be read here";

	/** Refusal of a repository whose settings bring in another file. */
	static final String CONFIG_INCLUDES = "This repository's Git configuration includes another file, so it cannot be read here";

	/** Files through which Git reads another repository, relative to the Git folder. */
	private static final List<String> REDIRECTS = List.of("objects/info/alternates",
		"objects/info/http-alternates", "commondir", "gitdir");

	/** An include anywhere in a configuration, wherever its line starts. */
	private static final Pattern INCLUDE = Pattern.compile("\\[\\s*include", Pattern.CASE_INSENSITIVE);

	/** Largest configuration file read. */
	private static final long MAX_CONFIG_BYTES = 1L << 20;

	/**
	 * Opens the repository in {@code folder}, bare or with its files.
	 *
	 * @throws InvalidInputException if there is none
	 * @throws ForbiddenException if it reaches outside its folder
	 */
	static Repository open(Path folder) throws IOException {
		Path git = folder.resolve(".git");
		if (Files.exists(git, LinkOption.NOFOLLOW_LINKS)) {
			if (!isPlainFolder(git)) throw new ForbiddenException(GIT_ELSEWHERE);
		} else {
			git = folder;
			if (!isPlainFolder(git.resolve("objects")) || !Files.isRegularFile(git.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)) {
				throw new InvalidInputException(NOT_A_REPOSITORY);
			}
		}
		for (String redirect : REDIRECTS) {
			if (Files.exists(git.resolve(redirect), LinkOption.NOFOLLOW_LINKS)) throw new ForbiddenException(SHARES_ANOTHER);
		}
		requireNoLinks(git);
		for (String name : List.of("config", "config.worktree")) requireNoIncludes(git.resolve(name));
		return new FileRepositoryBuilder().setGitDir(git.toFile()).setMustExist(true).build();
	}

	private static boolean isPlainFolder(Path path) throws IOException {
		if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false;
		return !isLink(Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS));
	}

	/** A symbolic link, or a Windows junction, which Java reports as neither file nor link. */
	private static boolean isLink(BasicFileAttributes attributes) {
		return attributes.isSymbolicLink() || attributes.isOther();
	}

	private static void requireNoLinks(Path git) throws IOException {
		Files.walkFileTree(git, new SimpleFileVisitor<>() {
			@Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attributes) {
				return check(attributes);
			}
			@Override public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) {
				return check(attributes);
			}
			private FileVisitResult check(BasicFileAttributes attributes) {
				if (isLink(attributes)) throw new ForbiddenException(HAS_LINK);
				return FileVisitResult.CONTINUE;
			}
			@Override public FileVisitResult visitFileFailed(Path file, IOException e) {
				// Git's own locks and temporary files come and go
				if (e instanceof java.nio.file.NoSuchFileException) return FileVisitResult.CONTINUE;
				throw new java.io.UncheckedIOException(e);
			}
		});
	}

	private static void requireNoIncludes(Path config) throws IOException {
		if (!Files.exists(config, LinkOption.NOFOLLOW_LINKS)) return;
		if (Files.size(config) > MAX_CONFIG_BYTES) throw new ForbiddenException(CONFIG_INCLUDES);
		if (INCLUDE.matcher(new String(Files.readAllBytes(config), StandardCharsets.ISO_8859_1)).find()) {
			throw new ForbiddenException(CONFIG_INCLUDES);
		}
	}
}
