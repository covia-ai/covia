package covia.venue;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import convex.auth.ucan.UCAN;
import convex.core.crypto.AKeyPair;
import convex.core.data.*;
import convex.core.lang.RT;
import covia.adapter.UserAdapter;
import covia.exception.AuthException;
import covia.test.IntegrationTest;

/**
 * {@code user:list} while other users are deleted: a user deleted during the
 * listing is listed or left out, and the listing never fails because of it
 * (#756). Timing-dependent, so an integration test: a deletion has to land
 * between reading an account and summarising it.
 */
@IntegrationTest
class UserListDeleteRaceTest {

	@Test void listSurvivesConcurrentDeletes() throws Exception {
		Engine engine = Engine.createTemp(Maps.of(Config.HOSTNAME, "race.example"));
		try {
			Engine.addDemoAssets(engine);
			Users users = engine.getVenueState().users();
			UserAdapter adapter = (UserAdapter) engine.getAdapter("user");
			AtomicBoolean stop = new AtomicBoolean();
			Thread churn = new Thread(() -> {
				while (!stop.get()) {
					List<AString> batch = new ArrayList<>();
					for (int i = 0; i < 20; i++) {
						AString did = UCAN.toDIDKey(AKeyPair.generate().getAccountKey());
						users.create(did);
						batch.add(did);
					}
					for (AString did : batch) engine.deleteUser(engine.venueContext(), did);
				}
			});
			churn.start();
			String failure = null;
			try {
				for (int i = 0; i < 3000 && failure == null; i++) {
					try {
						ACell listed = adapter.list(engine.venueContext());
						AVector<?> entries = RT.ensureVector(RT.getIn(listed, "users"));
						assertEquals(entries.count(), RT.ensureLong(RT.getIn(listed, "total")).longValue());
					} catch (AuthException e) {
						failure = e.getMessage();
					}
				}
			} finally {
				stop.set(true);
				churn.join();
			}
			assertNull(failure, "user:list failed while users were deleted");
		} finally {
			engine.close();
		}
	}
}
