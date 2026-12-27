package covia.adapter.git;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;

import convex.auth.ucan.Capability;
import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.AVector;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/** A venue with the Git adapter, and a file root per given folder, for one test class. */
final class GitFixture implements AutoCloseable {

	final Engine engine;
	final GitAdapter adapter = new GitAdapter();

	/** A signed-in user, who can sign grants. */
	record User(AKeyPair key, AString did, RequestContext ctx) {}

	GitFixture(AMap<AString, ACell> limits, Path readOnlyRoot, Path writableRoot) throws Exception {
		AMap<AString, ACell> roots = Maps.empty();
		if (readOnlyRoot != null) roots = roots.assoc(Strings.create("projects"),
			Maps.of("path", readOnlyRoot.toAbsolutePath().toString(), "readOnly", true));
		if (writableRoot != null) roots = roots.assoc(Strings.create("work"),
			Maps.of("path", writableRoot.toAbsolutePath().toString()));
		engine = Engine.createTemp(Maps.of(
			Config.USERS, Maps.of(Config.AUTO_CREATE, true),
			Config.ADAPTERS, Maps.of("git", Maps.of("limits", limits), "file", Maps.of("roots", roots))));
		engine.registerAdapter(adapter);
		Engine.addDemoAssets(engine);
	}

	static User user() {
		AKeyPair key = AKeyPair.generate();
		AString did = UCAN.toDIDKey(key.getAccountKey());
		return new User(key, did, RequestContext.of(did));
	}

	/** {@code user}'s context with a grant from {@code owner} of {@code ability} on {@code <owner>/<path>}. */
	RequestContext granted(User user, User owner, String path, AString ability) {
		UCAN token = UCAN.create(owner.key(), UCAN.fromDIDKey(user.did()), System.currentTimeMillis() / 1000 + 3600,
			Vectors.of(Capability.create(Strings.create(owner.did() + "/" + path), ability)), Vectors.empty());
		return user.ctx().withProofs(Vectors.of(token.toMap()));
	}

	private Job job(RequestContext ctx, String op, Object... fields) {
		return engine.jobs().invokeOperation("v/ops/git/" + op, Maps.of(fields), ctx);
	}

	/** Runs an operation that must succeed. */
	ACell run(RequestContext ctx, String op, Object... fields) {
		Job job = job(ctx, op, fields);
		ACell result = job.awaitResult(30_000);
		assertEquals(Status.COMPLETE, job.getStatus(), () -> op + ": " + job.getErrorMessage());
		return result;
	}

	/** Runs an operation that must be refused with {@code message}, or with any if that is null. */
	void refused(String message, RequestContext ctx, String op, Object... fields) {
		Job job = job(ctx, op, fields);
		try {
			job.awaitResult(30_000);
		} catch (covia.exception.CoviaException e) {
			// The status says it below
		}
		assertTrue(job.isFinished() && job.getStatus() != Status.COMPLETE, () -> op + " must be refused: " + job.getOutput());
		String error = String.valueOf(job.getErrorMessage());
		if (message != null) assertTrue(error.contains(message), () -> op + " said: " + error);
	}

	static String text(ACell result, Object... path) {
		ACell value = RT.getIn(result, path);
		return (value == null) ? null : value.toString();
	}

	/** A commit's change that writes text. */
	static ACell write(String path, String content) {
		return Maps.of("path", path, "content", content);
	}

	static ACell delete(String path) {
		return Maps.of("path", path, "delete", true);
	}

	/** Creates a repository, and returns its first commit. */
	String create(User owner, String repo) {
		return text(run(owner.ctx(), "create-repository", "repo", repo), "commit");
	}

	String commit(RequestContext ctx, String repo, String branch, String expected, ACell... changes) {
		AVector<ACell> all = Vectors.create(changes);
		return text(run(ctx, "commit", "repo", repo, "branch", branch, "expected", expected,
			"message", "Change " + branch, "changes", all), "commit");
	}

	String read(RequestContext ctx, String repo, String at, String path) {
		return text(run(ctx, "read", "repo", repo, "at", at, "path", path), "content");
	}

	@Override
	public void close() {
		engine.close();
	}
}
