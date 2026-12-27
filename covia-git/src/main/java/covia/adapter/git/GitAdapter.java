package covia.adapter.git;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.PersonIdent;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.revwalk.RevWalk;

import convex.auth.ucan.Capability;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.adapter.FileAdapter;
import covia.adapter.FileOperations;
import covia.api.Fields;
import covia.exception.AuthException;
import covia.exception.ForbiddenException;
import covia.exception.InvalidDefinitionException;
import covia.exception.InvalidInputException;
import covia.exception.NotFoundException;
import covia.exception.UnavailableException;
import covia.exception.UnsupportedException;
import covia.venue.AdapterState;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Git repositories as grid operations. The {@code repo} a caller names is one of:
 *
 * <ul>
 *   <li><b>A lattice repository</b> (the default), kept in the venue for its
 *       owner as a DLFS drive is: {@code <repo>} for the caller's own,
 *       {@code <did>/git/<repo>} for another user's. Its owner may do
 *       everything; anyone else needs a grant of {@code crud/read},
 *       {@code crud/write} or {@code crud/delete} on {@code git/<repo>}, or on
 *       one branch, {@code git/<repo>/heads/<branch>}.</li>
 *   <li><b>An ordinary repository</b> in a read-only file root,
 *       {@code file://<root>/<folder>}, to read as {@code file:read} reads.</li>
 * </ul>
 *
 * <p>The contract is venue/docs/adapters/GIT.md. This class authorises and
 * reads input; {@link GitStore} keeps lattice repositories, {@link GitReader}
 * reads either kind and {@link GitWriter} builds commits.</p>
 */
public class GitAdapter extends AAdapter {

	private static final AString K_REPO = Strings.intern("repo");
	private static final AString K_REPOSITORIES = Strings.intern("repositories");
	private static final AString K_LIMITS = Strings.intern("limits");
	private static final AString K_AT = Strings.intern("at");
	private static final AString K_AFTER = Strings.intern("after");
	private static final AString K_LIMIT = Strings.intern("limit");
	private static final AString K_PATHS = Strings.intern("paths");
	private static final AString K_MODE = Strings.intern("mode");
	private static final AString K_EXPECTED = Strings.intern("expected");
	private static final AString K_DELETE = Strings.intern("delete");
	private static final AString K_INTO = Strings.intern("into");
	private static final AString K_RESOLUTIONS = Strings.intern("resolutions");
	private static final AString K_MERGED = Strings.intern("merged");
	private static final AString K_CONFLICTS = Strings.intern("conflicts");
	private static final AString K_DELETED = Strings.intern("deleted");

	/** The input fields that carry a file's content, as {@code file:write} takes them. */
	private static final List<AString> CONTENT_FIELDS = List.of(Strings.intern("content"),
		Strings.intern("value"), Strings.intern("bytes"), Strings.intern("contentRef"));

	private static final String GIT = "git";
	private static final String GIT_PREFIX = GIT + "/";
	private static final String FILE_SCHEME = "file://";

	private static final String DEFAULT_BRANCH = "main";
	private static final String DEFAULT_AUTHOR = "Covia";
	private static final String FIRST_MESSAGE = "Create repository";
	private static final long DEFAULT_LOG = 50;
	private static final long MAX_LOG = 500;

	private static final Pattern REPOSITORY_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");

	/** Refusal of a repository that is missing or not named as one. */
	static final String BAD_REPOSITORY = "'repo' is required: the name of your own repository, <user>/git/<name> for another "
		+ "user's, or file://<root>/<folder> for one in a file root. A name has up to 100 letters, digits, '.', '_' and '-'";

	/** Refusal of a change to an ordinary repository. */
	static final String HOST_READ_ONLY = "A repository in a file root can only be read here";

	/** Refusal of an ordinary repository where the venue has its file adapter switched off. */
	static final String NO_FILE_ROOTS = "This venue has no file roots, because its file adapter is switched off";

	/** Refusal of an ordinary repository in a root that venue operations can write to. */
	static final String ROOT_WRITABLE = "Git repositories are read only from a file root configured with readOnly: true";

	/** Refusal of a missing field, before its name. */
	static final String REQUIRED = "Required, and not empty: ";

	/** Refusal of a branch or tag name, before it. */
	static final String BAD_NAME = "Not a name for a branch or a tag here. Use letters, digits, '-', '_', '.' and '/', "
		+ "without starting with heads/, tags/, remotes/ or refs/: ";

	/** Refusal of a field that must be a full commit id, before its name. */
	static final String NOT_AN_ID = "Must be a commit's full id, 40 characters 0-9 and a-f: ";

	/** Refusal of an entry in changes or resolutions that says nothing or two things, before its path. */
	static final String BAD_CHANGE = "Each file needs either its content (content, value, bytes or contentRef) or delete: true: ";

	/** Refusal of a deletion of the default branch. */
	static final String DEFAULT_BRANCH_KEPT = "This is the repository's default branch, which cannot be deleted";

	/** Refusal of a log limit. */
	static final String BAD_LIMIT = "'limit' must be a whole number from 1 to " + MAX_LOG;

	/** Refusal of an operation that took too long. */
	static final String OUT_OF_TIME = "This took longer than one Git operation may on this venue. Name fewer files or a later commit";

	/** Refusal of a repository that Git cannot read. */
	static final String UNREADABLE = "Git could not read this repository; it may be damaged or being changed";

	/** Refusal to the public principal, which every anonymous caller shares and so can own nothing. */
	static final String PUBLIC_HAS_NONE = "Git repositories belong to a signed-in user, and the public principal has none";

	static {
		IsolatedGit.install();
	}

	private volatile GitLimits limits = GitLimits.DEFAULT;

	@Override
	public String getName() {
		return GIT;
	}

	@Override
	public String getDescription() {
		return "Git repositories: keep versioned files in the venue with branches, commits and merges, private to "
			+ "their owner unless granted, and read ordinary repositories in the venue's read-only file roots. "
			+ "Nothing here contacts a remote host.";
	}

	@Override
	public void configure(AMap<AString, ACell> config, boolean strict) {
		limits = GitLimits.of(config.get(K_LIMITS), strict);
	}

	@Override
	protected void installAssets() {
		installAsset("git/create-repository", "/adapters/git/createRepository.json");
		installAsset("git/list-repositories", "/adapters/git/listRepositories.json");
		installAsset("git/delete-repository", "/adapters/git/deleteRepository.json");
		installAsset("git/branches", "/adapters/git/branches.json");
		installAsset("git/log", "/adapters/git/log.json");
		installAsset("git/show", "/adapters/git/show.json");
		installAsset("git/diff", "/adapters/git/diff.json");
		installAsset("git/list", "/adapters/git/list.json");
		installAsset("git/read", "/adapters/git/read.json");
		installAsset("git/commit", "/adapters/git/commit.json");
		installAsset("git/merge", "/adapters/git/merge.json");
		installAsset("git/create-branch", "/adapters/git/createBranch.json");
		installAsset("git/delete-branch", "/adapters/git/deleteBranch.json");
		installAsset("git/create-tag", "/adapters/git/createTag.json");
		installSkill("data/git", "/adapters/git/skill.json");
	}

	@Override
	public void deleteUserState(AString did, AdapterState state) {
		GitStore.deleteUser(did, state);
	}

	@Override
	public CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString, ACell> meta, ACell input) {
		String subOp = getSubOperation(meta);
		if (subOp == null) throw new InvalidDefinitionException("Insufficient specification for Git operation");
		AMap<AString, ACell> fields = RT.ensureMap(input);
		AMap<AString, ACell> in = (fields == null) ? Maps.empty() : fields;
		Work work = switch (subOp) {
			case "createRepository" -> () -> createRepository(ctx, in);
			case "listRepositories" -> () -> listRepositories(ctx);
			case "deleteRepository" -> () -> deleteRepository(ctx, in);
			case "branches" -> () -> reading(ctx, in, one(null), GitReader::branches);
			case "log" -> () -> log(ctx, in);
			case "show" -> () -> show(ctx, in);
			case "diff" -> () -> diff(ctx, in);
			case "list" -> () -> list(ctx, in);
			case "read" -> () -> read(ctx, in);
			case "commit" -> () -> commit(ctx, in);
			case "merge" -> () -> merge(ctx, in);
			case "createBranch" -> () -> createBranch(ctx, in);
			case "deleteBranch" -> () -> deleteBranch(ctx, in);
			case "createTag" -> () -> createTag(ctx, in);
			default -> throw new UnsupportedException("Unsupported Git operation: " + subOp);
		};
		return CompletableFuture.supplyAsync(() -> {
			try {
				return work.run();
			} catch (IOException e) {
				throw new UnavailableException(UNREADABLE, e);
			}
		}, VIRTUAL_EXECUTOR);
	}

	private interface Work {
		ACell run() throws IOException;
	}

	private interface Reading {
		ACell of(GitReader reader) throws IOException;
	}

	// ========== Where a repository is, and who may use it ==========

	/**
	 * What {@code repo} names.
	 *
	 * @param resource the lattice repository as a capability names it, or the {@code file://} reference
	 * @param name a lattice repository's name, or null for an ordinary one
	 */
	private record Address(AString resource, String name) {
		/** The repository, or with {@code part} its branch {@code heads/…} or tag {@code tags/…}. */
		AString at(String part) {
			return (part == null) ? resource : Strings.create(resource + "/" + part);
		}

		/** Where the repository is one entry among others. */
		AString parent() {
			String whole = resource.toString();
			return Strings.create(whole.substring(0, whole.length() - name.length() - 1));
		}
	}

	private Address address(AMap<AString, ACell> input) {
		AString given = RT.ensureString(input.get(K_REPO));
		if (given == null) throw new InvalidInputException(BAD_REPOSITORY);
		if (given.toString().startsWith(FILE_SCHEME)) return new Address(given, null);
		AString full = engine.expandPath(given);
		AString owner = Engine.ownerOf(full);
		String name = full.toString();
		if (owner != null) name = name.substring(Math.min(name.length(), owner.toString().length() + 1));
		if (name.startsWith(GIT_PREFIX)) name = name.substring(GIT_PREFIX.length());
		else if (owner != null) throw new InvalidInputException(BAD_REPOSITORY);
		if (!REPOSITORY_NAME.matcher(name).matches()) throw new InvalidInputException(BAD_REPOSITORY);
		String resource = GIT_PREFIX + name;
		return new Address(Strings.create(owner == null ? resource : owner + "/" + resource), name);
	}

	private Address latticeAddress(AMap<AString, ACell> input) {
		Address address = address(input);
		if (address.name() == null) throw new ForbiddenException(HOST_READ_ONLY);
		return address;
	}

	/** The owner's repositories, once the caller is authorised for the resource. */
	private GitStore authorise(RequestContext ctx, AString resource, AString ability) {
		AString owner = engine.requireLocalAccess(ctx, resource, ability);
		if (owner == null || engine.isPublicPrincipal(owner)) throw new AuthException(PUBLIC_HAS_NONE);
		return new GitStore(adapterState(owner), owner, limits);
	}

	/**
	 * Authorises a new branch or tag: the write covers its own name and, since
	 * it adds an entry there, the level that holds it.
	 */
	private GitStore authoriseNew(RequestContext ctx, Address address, String part) {
		authorise(ctx, address.at(part.substring(0, part.lastIndexOf('/'))), Capability.CRUD_WRITE);
		return authorise(ctx, address.at(part), Capability.CRUD_WRITE);
	}

	/**
	 * Reads a repository of either kind, within the time one operation may take,
	 * once the caller may read each of {@code versions}, at least one. A null or
	 * a commit id among them takes the whole repository.
	 */
	private ACell reading(RequestContext ctx, AMap<AString, ACell> input, List<String> versions, Reading reading)
			throws IOException {
		Address address = address(input);
		if (address.name() == null) {
			if (!(engine.getAdapter("file") instanceof FileAdapter files)) throw new UnavailableException(NO_FILE_ROOTS);
			FileAdapter.HostFolder folder = files.hostFolder(ctx, address.resource());
			if (!folder.readOnly()) throw new ForbiddenException(ROOT_WRITABLE);
			return inTime(() -> {
				try (Repository repository = HostRepositories.open(folder.path())) {
					return reading.of(new GitReader(repository, limits));
				}
			});
		}
		GitStore store = authorise(ctx, address.at(part(versions.getFirst())), Capability.CRUD_READ);
		for (String version : versions.subList(1, versions.size())) {
			authorise(ctx, address.at(part(version)), Capability.CRUD_READ);
		}
		GitStore.Version version = store.get(address.name());
		return inTime(() -> reading.of(new GitReader(new LatticeRepository(version), limits)));
	}

	/** The one version an operation reads, which may be null. */
	private static List<String> one(String version) {
		return java.util.Collections.singletonList(version);
	}

	/** What a version is to a capability: a branch, a tag, or null for the whole repository. */
	private static String part(String version) {
		if (version == null || GitReader.isCommitId(version)) return null;
		return version.startsWith("tags/") ? "tags/" + requireName(version.substring("tags/".length()))
			: "heads/" + requireName(version);
	}

	/** Runs work that a large or crafted repository could make long, and ends it when its time is up. */
	private <T> T inTime(Callable<T> work) throws IOException {
		Future<T> running = VIRTUAL_EXECUTOR.submit(work);
		try {
			return running.get(limits.millis(), TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			throw new InvalidInputException(OUT_OF_TIME);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedIOException();
		} catch (ExecutionException e) {
			Throwable cause = e.getCause();
			if (cause instanceof IOException io) throw io;
			if (cause instanceof java.io.UncheckedIOException io) throw io.getCause();
			if (cause instanceof RuntimeException runtime) throw runtime;
			throw new RuntimeException(cause);
		} finally {
			running.cancel(true);
		}
	}

	// ========== Input ==========

	private static String optional(AMap<AString, ACell> input, AString field) {
		AString value = RT.ensureString(input.get(field));
		if (value == null && input.get(field) != null) throw new InvalidInputException(REQUIRED + field);
		return (value == null) ? null : value.toString();
	}

	private static String require(AMap<AString, ACell> input, AString field) {
		String value = optional(input, field);
		if (value == null || value.isBlank()) throw new InvalidInputException(REQUIRED + field);
		return value;
	}

	private static ObjectId requireId(AMap<AString, ACell> input, AString field) {
		String id = require(input, field);
		if (!GitReader.isCommitId(id)) throw new InvalidInputException(NOT_AN_ID + field);
		return ObjectId.fromString(id);
	}

	/** A branch or tag name that means one thing everywhere: to Git, in a capability and as a version. */
	private static String requireName(String name) {
		boolean usable = Repository.isValidRefName(Constants.R_HEADS + name) && !name.startsWith("-")
			&& name.indexOf('%') < 0 && name.indexOf('#') < 0 && !name.equals(Constants.HEAD)
			&& !GitReader.isCommitId(name);
		for (String prefix : List.of("heads/", "tags/", "remotes/", "refs/")) usable &= !name.startsWith(prefix);
		if (!usable) throw new InvalidInputException(BAD_NAME + name);
		return name;
	}

	private String path(String path) {
		int start = 0;
		int end = path.length();
		while (start < end && path.charAt(start) == '/') start++;
		while (end > start && path.charAt(end - 1) == '/') end--;
		String relative = path.substring(start, end);
		return relative.isEmpty() ? relative : GitReader.requirePath(relative, limits);
	}

	private List<String> paths(AMap<AString, ACell> input) {
		List<String> paths = new ArrayList<>();
		AVector<ACell> given = RT.ensureVector(input.get(K_PATHS));
		if (given == null && input.get(K_PATHS) != null) throw new InvalidInputException(REQUIRED + K_PATHS);
		if (given != null) for (ACell path : given) {
			if (!(path instanceof AString) || path(path.toString()).isEmpty()) throw new InvalidInputException(REQUIRED + K_PATHS);
			paths.add(path(path.toString()));
		}
		return paths;
	}

	/** The files a commit writes and deletes, or a merge's resolutions, with their content read as the caller. */
	private List<GitWriter.Change> changes(RequestContext ctx, AMap<AString, ACell> input, AString field) throws IOException {
		List<GitWriter.Change> changes = new ArrayList<>();
		ACell value = input.get(field);
		if (value == null) return changes;
		AVector<ACell> given = RT.ensureVector(value);
		if (given == null) throw new InvalidInputException(REQUIRED + field);
		if (given.count() > limits.changes()) throw new InvalidInputException(GitWriter.TOO_MANY_CHANGES + limits.changes());
		long bytes = 0;
		for (ACell item : given) {
			AMap<AString, ACell> change = RT.ensureMap(item);
			if (change == null) throw new InvalidInputException(REQUIRED + field);
			String path = path(require(change, Fields.PATH));
			if (path.isEmpty()) throw new InvalidInputException(REQUIRED + Fields.PATH);
			boolean delete = CVMBool.TRUE.equals(change.get(K_DELETE));
			boolean hasContent = CONTENT_FIELDS.stream().anyMatch(change::containsKey);
			if (delete == hasContent) throw new InvalidInputException(BAD_CHANGE + path);
			if (delete) {
				changes.add(new GitWriter.Change(path, null));
				continue;
			}
			byte[] content;
			try (InputStream in = FileOperations.inputContent(change, engine, ctx)) {
				content = in.readNBytes((int) limits.fileBytes() + 1);
			}
			if (content.length > limits.fileBytes()) throw new InvalidInputException(GitReader.FILE_TOO_LARGE + limits.fileBytes());
			bytes += content.length;
			if (bytes > limits.commitBytes()) throw new InvalidInputException(GitWriter.COMMIT_TOO_LARGE + limits.commitBytes());
			changes.add(new GitWriter.Change(path, content));
		}
		return changes;
	}

	/** Who a commit is by: as given, else the repository's own default, else the venue's software. Never a DID. */
	private PersonIdent author(ACell given, ACell repositoryDefault) {
		AMap<AString, ACell> author = RT.ensureMap(given != null ? given : repositoryDefault);
		if (author == null && given != null) throw new InvalidInputException(REQUIRED + GitReader.K_AUTHOR);
		String name = (author == null) ? DEFAULT_AUTHOR : require(author, Fields.NAME);
		String email = (author == null) ? null : optional(author, GitReader.K_EMAIL);
		return new PersonIdent(name, (email == null) ? "" : email,
			Instant.ofEpochMilli(engine.currentTimestamp().longValue()), ZoneOffset.UTC);
	}

	// ========== Repositories ==========

	private ACell createRepository(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String branch = optional(input, GitReader.K_BRANCH);
		branch = (branch == null) ? DEFAULT_BRANCH : requireName(branch);
		ACell author = input.get(GitReader.K_AUTHOR);
		PersonIdent by = author(author, null);
		authorise(ctx, address.parent(), Capability.CRUD_WRITE);
		GitStore store = authorise(ctx, address.resource(), Capability.CRUD_WRITE);
		engine.admitOwner(store.owner());
		LatticeRepository repository = new LatticeRepository(GitStore.empty(branch, author));
		ObjectId first = new GitWriter(repository, limits).first(by, FIRST_MESSAGE);
		store.create(address.name(), branch, author, first, repository.written());
		return Maps.of(K_REPO, address.name(), GitReader.K_BRANCH, branch, GitReader.K_COMMIT, first.name());
	}

	private ACell listRepositories(RequestContext ctx) {
		AVector<ACell> repositories = Vectors.empty();
		AString own = Strings.create(GIT);
		engine.requireAuthority(ctx, own, Capability.CRUD_READ);
		if (ctx.getUserDID() == null || engine.isPublicPrincipal(ctx.getUserDID())) return Maps.of(K_REPOSITORIES, repositories);
		for (Map.Entry<String, GitStore.Version> entry : authorise(ctx, own, Capability.CRUD_READ).list().entrySet()) {
			repositories = repositories.conj(Maps.of(Fields.NAME, entry.getKey(),
				GitReader.K_DEFAULT, entry.getValue().branch(), GitReader.K_SIZE, CVMLong.create(entry.getValue().size())));
		}
		return Maps.of(K_REPOSITORIES, repositories);
	}

	private ACell deleteRepository(RequestContext ctx, AMap<AString, ACell> input) {
		Address address = latticeAddress(input);
		boolean deleted = authorise(ctx, address.resource(), Capability.CRUD_DELETE).delete(address.name());
		if (!deleted) throw new NotFoundException(GitStore.NO_REPOSITORY + address.name(), address.name());
		return Maps.of(K_DELETED, CVMBool.TRUE);
	}

	// ========== Reading ==========

	private ACell log(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String at = optional(input, K_AT);
		String given = optional(input, Fields.PATH);
		String path = (given == null || path(given).isEmpty()) ? null : path(given);
		String after = (input.get(K_AFTER) == null) ? null : requireId(input, K_AFTER).name();
		long limit = DEFAULT_LOG;
		if (input.get(K_LIMIT) != null) {
			if (!(input.get(K_LIMIT) instanceof CVMLong n) || n.longValue() < 1 || n.longValue() > MAX_LOG) {
				throw new InvalidInputException(BAD_LIMIT);
			}
			limit = n.longValue();
		}
		long count = limit;
		return reading(ctx, input, one(at), reader -> reader.log(at, path, count, after));
	}

	private ACell show(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String at = optional(input, K_AT);
		return reading(ctx, input, one(at), reader -> reader.show(at));
	}

	private ACell diff(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String from = require(input, GitReader.K_FROM);
		String to = optional(input, GitReader.K_TO);
		List<String> paths = paths(input);
		return reading(ctx, input, java.util.Arrays.asList(from, to), reader -> reader.diff(from, to, paths));
	}

	private ACell list(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String at = optional(input, K_AT);
		String given = optional(input, Fields.PATH);
		String path = (given == null) ? "" : path(given);
		return reading(ctx, input, one(at), reader -> reader.list(at, path));
	}

	private ACell read(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		String at = optional(input, K_AT);
		String path = path(require(input, Fields.PATH));
		if (path.isEmpty()) throw new InvalidInputException(REQUIRED + Fields.PATH);
		String mode = optional(input, K_MODE);
		return reading(ctx, input, one(at), reader -> {
			GitReader.GitFile file = reader.read(at, path);
			AMap<AString, ACell> result = file.link()
				? Maps.of(GitReader.K_TARGET, new String(file.bytes(), StandardCharsets.UTF_8))
				// With no reference to give, "auto" answers for a binary file with its size and type alone
				: RT.ensureMap(FileOperations.content(path.substring(path.lastIndexOf('/') + 1), file.bytes(), mode,
					Maps.empty(), engine, input));
			return result.assoc(GitReader.K_COMMIT, Strings.create(file.commit()));
		});
	}

	// ========== Changing ==========

	private ACell commit(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String branch = requireName(require(input, GitReader.K_BRANCH));
		ObjectId expected = requireId(input, K_EXPECTED);
		String message = require(input, GitReader.K_MESSAGE);
		GitStore store = authorise(ctx, address.at("heads/" + branch), Capability.CRUD_WRITE);
		GitStore.Version version = store.get(address.name());
		String ref = Constants.R_HEADS + branch;
		version.requireAt(ref, expected);
		PersonIdent author = author(input.get(GitReader.K_AUTHOR), version.author());
		List<GitWriter.Change> changes = changes(ctx, input, GitReader.K_CHANGES);
		LatticeRepository repository = new LatticeRepository(version);
		ObjectId commit = new GitWriter(repository, limits).commit(expected, changes, author, message);
		store.publish(address.name(), ref, expected, commit, repository.written());
		return Maps.of(GitReader.K_BRANCH, branch, GitReader.K_COMMIT, commit.name());
	}

	private ACell merge(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String into = requireName(require(input, K_INTO));
		String from = require(input, GitReader.K_FROM);
		ObjectId expected = requireId(input, K_EXPECTED);
		String given = optional(input, GitReader.K_MESSAGE);
		String message = (given == null || given.isBlank()) ? "Merge " + from + " into " + into : given;
		// It reads both sides: what conflicts tells what is in them
		authorise(ctx, address.at(part(from)), Capability.CRUD_READ);
		authorise(ctx, address.at("heads/" + into), Capability.CRUD_READ);
		GitStore store = authorise(ctx, address.at("heads/" + into), Capability.CRUD_WRITE);
		GitStore.Version version = store.get(address.name());
		String ref = Constants.R_HEADS + into;
		version.requireAt(ref, expected);
		PersonIdent author = author(input.get(GitReader.K_AUTHOR), version.author());
		List<GitWriter.Change> resolutions = changes(ctx, input, K_RESOLUTIONS);
		LatticeRepository repository = new LatticeRepository(version);
		GitWriter.Merged merged = inTime(() -> new GitWriter(repository, limits)
			.merge(expected, commitId(repository, from), resolutions, author, message));
		if (merged.commit() == null) {
			AVector<ACell> conflicts = Vectors.empty();
			for (String path : merged.conflicts()) conflicts = conflicts.conj(Strings.create(path));
			return Maps.of(K_MERGED, CVMBool.FALSE, K_CONFLICTS, conflicts);
		}
		if (!merged.commit().equals(expected)) {
			store.publish(address.name(), ref, expected, merged.commit(), repository.written());
		}
		return Maps.of(K_MERGED, CVMBool.TRUE, GitReader.K_BRANCH, into, GitReader.K_COMMIT, merged.commit().name());
	}

	private ObjectId commitId(Repository repository, String version) throws IOException {
		try (RevWalk walk = new RevWalk(repository)) {
			return new GitReader(repository, limits).commit(walk, version).getId();
		}
	}

	private ACell createBranch(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String branch = requireName(require(input, GitReader.K_BRANCH));
		String from = optional(input, GitReader.K_FROM);
		authorise(ctx, address.at(part(from)), Capability.CRUD_READ);
		GitStore store = authoriseNew(ctx, address, "heads/" + branch);
		ObjectId commit = commitId(new LatticeRepository(store.get(address.name())), from);
		store.publish(address.name(), Constants.R_HEADS + branch, null, commit, Map.of());
		return Maps.of(GitReader.K_BRANCH, branch, GitReader.K_COMMIT, commit.name());
	}

	private ACell deleteBranch(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String branch = requireName(require(input, GitReader.K_BRANCH));
		ObjectId expected = requireId(input, K_EXPECTED);
		GitStore store = authorise(ctx, address.at("heads/" + branch), Capability.CRUD_DELETE);
		if (store.get(address.name()).branch().equals(branch)) throw new ForbiddenException(DEFAULT_BRANCH_KEPT);
		store.deleteBranch(address.name(), Constants.R_HEADS + branch, expected);
		return Maps.of(K_DELETED, CVMBool.TRUE);
	}

	private ACell createTag(RequestContext ctx, AMap<AString, ACell> input) throws IOException {
		Address address = latticeAddress(input);
		String tag = requireName(require(input, Fields.NAME));
		String at = optional(input, K_AT);
		String message = optional(input, GitReader.K_MESSAGE);
		authorise(ctx, address.at(part(at)), Capability.CRUD_READ);
		GitStore store = authoriseNew(ctx, address, "tags/" + tag);
		GitStore.Version version = store.get(address.name());
		LatticeRepository repository = new LatticeRepository(version);
		ObjectId commit = commitId(repository, at);
		ObjectId target = (message == null || message.isBlank()) ? commit : new GitWriter(repository, limits)
			.tag(tag, commit, author(input.get(GitReader.K_AUTHOR), version.author()), message);
		store.publish(address.name(), Constants.R_TAGS + tag, null, target, repository.written());
		return Maps.of(Fields.NAME, tag, GitReader.K_COMMIT, commit.name());
	}
}
