package covia.adapter.git;

import java.nio.file.Files;
import java.nio.file.Path;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.lang.RT;
import covia.adapter.AAdapter;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.ModuleClassLoader;
import covia.venue.RequestContext;

/** Child-process entry point for {@link GitModuleIT}. */
public final class GitModuleSmokeMain {
	private GitModuleSmokeMain() {}

	public static void main(String[] args) throws Exception {
		// The module jar, then a folder holding the ordinary repository "plain"
		AMap<AString, ACell> config = Maps.of(
			Config.MODULES, Vectors.of(Maps.of("path", args[0])),
			Config.ADAPTERS, Maps.of("file", Maps.of("roots",
				Maps.of("projects", Maps.of("path", args[1], "readOnly", true)))),
			Config.USERS, Maps.of(Config.AUTO_CREATE, true));
		Engine engine = Engine.createRealTime(config);
		try {
			Engine.addDemoAssets(engine);
			AAdapter adapter = engine.getAdapter("git");
			if (adapter == null) throw new AssertionError("Git adapter did not load");
			ClassLoader loader = adapter.getClass().getClassLoader();
			if (!(loader instanceof ModuleClassLoader)) {
				throw new AssertionError("Adapter was not loaded as a module: " + loader);
			}
			if (Class.forName("org.eclipse.jgit.lib.Repository", false, loader).getClassLoader() != loader) {
				throw new AssertionError("JGit leaked onto the venue classpath");
			}
			if (engine.resolvePath(Strings.create("v/skills/data/git"), engine.venueContext()) == null) {
				throw new AssertionError("Git module skill was not installed");
			}

			RequestContext user = RequestContext.of(Strings.create("did:key:zGitModuleSmoke"));
			String at = commitOf(run(engine, user, "create-repository", Maps.of("repo", "smoke")));
			at = commitOf(run(engine, user, "commit", change(at, "main", "ours", "base")));
			run(engine, user, "create-branch", Maps.of("repo", "smoke", "branch", "side"));
			run(engine, user, "commit", change(at, "side", "theirs", "side"));
			at = commitOf(run(engine, user, "commit", change(at, "main", "ours", "main")));
			run(engine, user, "merge", Maps.of("repo", "smoke", "into", "main", "from", "side", "expected", at));
			for (String file : new String[] {"ours", "theirs"}) {
				ACell read = run(engine, user, "read", Maps.of("repo", "smoke", "path", file));
				String expected = file.equals("ours") ? "main" : "side";
				if (!expected.equals(RT.getIn(read, "content").toString())) throw new AssertionError("Bad merge: " + read);
			}

			ACell plain = run(engine, user, "read", Maps.of("repo", "file://projects/plain", "path", "a.txt"));
			if (!"plain".equals(RT.getIn(plain, "content").toString())) throw new AssertionError("Bad read: " + plain);
			if (Files.exists(Path.of(System.getProperty("user.home"), ".config", "jgit"))) {
				throw new AssertionError("JGit wrote in the user's home folder");
			}
			System.out.println("GIT_MODULE_SMOKE_OK");
		} finally {
			engine.close();
		}
	}

	private static AMap<AString, ACell> change(String expected, String branch, String path, String content) {
		return Maps.of("repo", "smoke", "branch", branch, "expected", expected, "message", "Change",
			"changes", Vectors.of(Maps.of("path", path, "content", content)));
	}

	private static String commitOf(ACell result) {
		return RT.getIn(result, "commit").toString();
	}

	private static ACell run(Engine engine, RequestContext user, String operation, AMap<AString, ACell> input) {
		Job job = engine.jobs().invokeOperation("v/ops/git/" + operation, input, user);
		ACell result = job.awaitResult(30_000);
		if (job.getStatus() != Status.COMPLETE) {
			throw new AssertionError(operation + " failed: " + job.getErrorMessage());
		}
		return result;
	}
}
