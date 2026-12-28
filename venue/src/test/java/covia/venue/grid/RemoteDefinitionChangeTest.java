package covia.venue.grid;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AString;
import convex.core.data.Blob;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.lang.RT;
import covia.adapter.rule.RuleAdapter;
import covia.api.Fields;
import covia.exception.ConflictException;
import covia.grid.Job;
import covia.grid.Status;
import covia.lattice.Cap;
import convex.auth.ucan.Capability;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.venue.Scheduler;
import covia.venue.TestEngine;
import covia.venue.TwoVenueTestServer;

/**
 * What a venue is about to change may change while it fetches a definition from
 * another venue. The fetch takes place before the transaction, which then
 * commits only over the state the fetch was made for.
 */
public class RemoteDefinitionChangeTest {
	private static final Engine engine = TwoVenueTestServer.ENGINE_A;

	private AString owner;
	private RequestContext ctx;
	/** Serves venue B's definitions at an address of its own. */
	private HttpServer publisher;
	/** Run once, while a definition is being fetched. */
	private final AtomicReference<Runnable> meanwhile = new AtomicReference<>();

	@BeforeEach void setup(TestInfo info) throws IOException {
		owner = TestEngine.uniqueDID(info);
		ctx = RequestContext.of(owner);
		publisher = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
		publisher.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		HttpClient client = HttpClient.newHttpClient();
		publisher.createContext("/", exchange -> {
			try (exchange) {
				Runnable change = meanwhile.getAndSet(null);
				if (change != null) change.run();
				var response = client.send(HttpRequest.newBuilder(URI.create("http://localhost:"
					+ TwoVenueTestServer.PORT_B + exchange.getRequestURI())).build(), HttpResponse.BodyHandlers.ofByteArray());
				response.headers().firstValue("Content-Type")
					.ifPresent(type -> exchange.getResponseHeaders().add("Content-Type", type));
				byte[] body = response.body();
				exchange.sendResponseHeaders(response.statusCode(), (body.length == 0) ? -1 : body.length);
				exchange.getResponseBody().write(body);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		});
		publisher.start();
	}

	@AfterEach void stop() { publisher.stop(0); }

	private String published(String path) {
		return "did:web:localhost%3A" + publisher.getAddress().getPort() + "/" + path;
	}

	private Job run(String operation, ACell input) {
		return engine.jobs().invokeOperation(operation, input, ctx);
	}

	/** An embedder's own transaction may cancel an event the scheduler has already read. */
	@Test void anEventCancelledWhileItsFireIsPreparedStaysCancelled() {
		Scheduler scheduler = engine.gridScheduler();
		Blob handle = scheduler.schedule(Strings.create(published("v/test/ops/echo")), Strings.create("x"), ctx,
			System.currentTimeMillis() + 3_600_000L, RT.ensureMap(Maps.of("every", 3_600_000L)), true);
		meanwhile.set(() -> engine.getVenueState().execute(draft -> assertTrue(draft.schedule().cancel(handle))));

		var fired = scheduler.trigger(handle, ctx);

		var failure = assertThrows(ExecutionException.class, () -> fired.get(10, TimeUnit.SECONDS));
		assertInstanceOf(ConflictException.class, failure.getCause());
		assertNull(meanwhile.get(), "the event was cancelled while its operation was being fetched");
		assertNull(engine.getVenueState().schedule().find(handle), "a cancelled event is not put back");
		assertEquals(0, scheduler.list(ctx).count());
		assertEquals(0, engine.jobs().getJobs(ctx).count(), "what did not fire leaves no Job");
	}

	@Test void aRuleChangedWhileItsGateIsCheckedIsNotOverwritten() {
		assertDoesNotThrow(() -> run("v/ops/rule/create", Maps.of(Fields.NAME, "kept", Capability.WITH, "w/x",
			Capability.CAN, Capability.CRUD_DELETE, Capability.NB, Maps.of(Cap.GATE, "v/test/ops/denygate"))).awaitResult(10_000));
		ACell update = Maps.of(Fields.NAME, "kept", Capability.NB, Maps.of(Cap.GATE, published("v/test/ops/allowgate")));
		meanwhile.set(() -> run("v/ops/rule/update",
			Maps.of(Fields.NAME, "kept", Fields.DESCRIPTION, "changed first")).awaitResult(10_000));

		Job overtaken = run("v/ops/rule/update", update);
		assertThrows(RuntimeException.class, () -> overtaken.awaitResult(10_000));
		assertEquals(Status.FAILED, overtaken.getStatus());
		assertEquals(RuleAdapter.RULE_CHANGED.formatted("kept"), overtaken.getErrorMessage());

		ACell changed = run("v/ops/rule/update", update).awaitResult(10_000);
		assertEquals(Strings.create("changed first"), RT.getIn(changed, Fields.DESCRIPTION));
		assertEquals(Strings.create(published("v/test/ops/allowgate")), RT.getIn(changed, Capability.NB, Cap.GATE));
	}
}
