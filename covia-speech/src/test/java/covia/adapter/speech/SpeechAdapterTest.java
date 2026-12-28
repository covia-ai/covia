package covia.adapter.speech;

import static covia.adapter.SettingRefusals.assertNothingTyped;
import static covia.adapter.SettingRefusals.TYPED;
import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.utils.SettingPaths;
import covia.adapter.messaging.MessagingMedia;
import covia.api.Fields;
import covia.exception.ConfigurationException;
import covia.venue.Credentials;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;

/**
 * Speech against a stand-in OpenAI-compatible API: a voice note is read with the
 * caller's own authority and transcribed; the operation keeps the media-hook contract
 * (anything but audio returns {@code {}}, silence returns no text); raw PCM travels as
 * WAV; speech is stored as Ogg/Opus in the caller's private drive, or said inline with
 * nothing stored and no job kept; each direction has its own engine; keys come from the
 * caller, the operator or nowhere; settings are refused when unsafe. The tests share
 * one stand-in and one adapter configuration, so they run one at a time.
 */
@Execution(ExecutionMode.SAME_THREAD)
class SpeechAdapterTest {

	static FakeSpeechApi api;
	static Engine engine;
	static SpeechAdapter adapter;
	static final AtomicInteger users = new AtomicInteger();
	static final byte[] VOICE = "OggS-a-voice-note".getBytes(StandardCharsets.UTF_8);

	AString owner;

	@BeforeAll static void start() throws Exception {
		api = new FakeSpeechApi();
		engine = Engine.createTemp(Maps.of(Config.USERS, Maps.of(Config.AUTO_CREATE, true), Config.ADAPTERS, Maps.of("http", Maps.of("allowedHosts", convex.core.data.Vectors.of("127.0.0.1")))));
		Engine.addDemoAssets(engine);
		adapter = new SpeechAdapter();
		engine.registerAdapter(adapter);
	}

	@AfterAll static void stop() {
		engine.close();
		api.close();
	}

	@BeforeEach void reset() {
		owner = Strings.create("did:test:speech:user" + users.incrementAndGet());
		api.requests.clear();
		api.requireKey = false;
		api.transcript = "{\"text\":\" Hello world. \",\"language\":\"english\",\"duration\":1.5}";
		engine.configureAdapter(SpeechAdapter.NAME, Maps.of("baseUrl", api.baseUrl()));
	}

	ACell run(AString caller, String op, ACell input) throws Exception {
		return engine.jobs().invokeOperation("v/ops/speech/" + op, input, RequestContext.of(caller)).awaitResult(10_000);
	}

	String save(String name, byte[] bytes, String type) throws Exception {
		String ref = owner + "/dlfs/media/" + name;
		engine.jobs().invokeOperation("v/ops/dlfs/create-drive", Maps.of("name", "media"),
			RequestContext.of(owner)).awaitResult(10_000);
		assertTrue(engine.createContent(Strings.create(ref), new ByteArrayInputStream(bytes), type, RequestContext.of(owner)));
		return ref;
	}

	@Test
	void aRefusalNeverRepeatsWhatWasTyped() {
		assertNothingTyped(SpeechAdapter::new, Maps.of(TYPED, TYPED), Maps.of("baseUrl", "ftp://" + TYPED), Maps.of("baseUrl", TYPED + " x"),
			Maps.of("engine", TYPED), Maps.of("speakEngine", TYPED), Maps.of("engine", "local", "local", TYPED));
		for (ACell local : new ACell[] {Maps.of(TYPED, TYPED), Maps.of("nativePath", TYPED + "\0"), Maps.of("transcribeModel", TYPED),
				Maps.of("speakModel", TYPED), Maps.of("prefetch", TYPED), Maps.of("threads", TYPED)}) {
			assertNothingTyped(SpeechAdapter::new, Maps.of("engine", "local", "speakEngine", "local", "local", local));
		}
	}

	@Test void aVoiceNoteIsTranscribedWithTheCallersOwnKeyAndAuthority() throws Exception {
		String ref = save("note.ogg", VOICE, "audio/ogg");
		engine.jobs().invokeOperation("v/ops/secret/set", Maps.of("name", "OPENAI_API_KEY", "value", "caller-key"),
			RequestContext.of(owner)).awaitResult(10_000);
		ACell result = run(owner, "transcribe", Maps.of("ref", ref, "language", "en"));
		assertEquals("Hello world.", RT.getIn(result, "text").toString(), "trimmed");
		assertEquals("english", RT.getIn(result, "language").toString());
		assertEquals(1.5, ((convex.core.data.prim.ANumeric) RT.getIn(result, "seconds")).doubleValue());
		assertEquals(SpeechAdapter.DEFAULT_TRANSCRIBE_MODEL, RT.getIn(result, "model").toString());
		assertEquals(OpenAiSpeechEngine.NAME, RT.getIn(result, "engine").toString());

		FakeSpeechApi.Request request = api.take();
		assertEquals("/v1/audio/transcriptions", request.path());
		assertEquals("Bearer caller-key", request.authorization());
		assertTrue(request.contentType().startsWith("multipart/form-data; boundary="), request.contentType());
		assertTrue(request.text().contains("filename=\"audio.ogg\""), "the extension names the format");
		assertTrue(request.text().contains("name=\"language\"\r\n\r\nen\r\n"));
		assertTrue(request.text().contains("OggS-a-voice-note"));

		AString stranger = Strings.create("did:test:speech:stranger" + users.incrementAndGet());
		assertThrows(Exception.class, () -> run(stranger, "transcribe", Maps.of("ref", ref)),
			"another user cannot have someone else's audio transcribed");
	}

	@Test void itServesAsAMediaOperation() throws Exception {
		String ref = save("voice.ogg", VOICE, "audio/ogg");
		AMap<AString, ACell> photo = RT.castMap(Maps.of("ref", ref, "kind", "photo", "mediaType", "image/jpeg",
			"caption", "", "authentication", Maps.of("authenticatedIdentity", "telegram:alice")));
		assertEquals(Maps.empty(), run(owner, "transcribe", photo), "not audio: passed through");
		assertTrue(api.requests.isEmpty(), "and nothing was sent");

		AMap<AString, ACell> voice = RT.castMap(Maps.of("ref", ref, "kind", "voice", "mediaType", "audio/ogg; codecs=opus",
			"file_id", "AwACAg", "size", VOICE.length, "caption", "", "authentication", Maps.of("authenticatedIdentity", "telegram:alice")));
		ACell heard = run(owner, "transcribe", voice);
		AMap<AString, ACell> attachment = MessagingMedia.processed(voice, heard);
		assertEquals("Hello world.", RT.getIn(attachment, "text").toString(), "the transcript joins the attachment");
		assertEquals(ref, RT.getIn(attachment, "ref").toString());

		api.transcript = "{\"text\":\"  \"}";
		ACell silence = run(owner, "transcribe", voice);
		assertNull(RT.getIn(silence, "text"), "silence has no text");
		assertNull(RT.getIn(MessagingMedia.processed(voice, silence), "text"), "and the media hook accepts it");
	}

	@Test void rawPcmTravelsAsWav() throws Exception {
		byte[] pcm = new byte[3200];
		String ref = save("dictation.pcm", pcm, "application/octet-stream");
		run(owner, "transcribe", Maps.of("ref", ref, "mediaType", "audio/L16; rate=8000"));
		byte[] body = api.take().body();
		String text = new String(body, StandardCharsets.ISO_8859_1);
		assertTrue(text.contains("filename=\"audio.wav\""));
		int riff = text.indexOf("RIFF");
		assertTrue(riff > 0, "a WAV header is added");
		assertEquals(8000, ByteBuffer.wrap(body, riff + 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt(), "at the declared rate");
		assertEquals(36 + pcm.length, ByteBuffer.wrap(body, riff + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref, "mediaType", "audio/L16", "sampleRate", 4000)))
			.contains(SpeechAdapter.INVALID_RATE));
	}

	@Test void audioTheCallerHoldsTravelsInline() throws Exception {
		byte[] pcm = new byte[3200];
		ACell heard = run(owner, "transcribe", Maps.of("bytes", java.util.Base64.getEncoder().encodeToString(pcm),
			"mediaType", "audio/L16", "sampleRate", 16_000, "language", "en"));
		assertEquals("Hello world.", RT.getIn(heard, "text").toString());
		byte[] body = api.take().body();
		String text = new String(body, StandardCharsets.ISO_8859_1);
		assertTrue(text.contains("filename=\"audio.wav\""), "raw PCM travels as WAV, as it does from a ref");
		int riff = text.indexOf("RIFF");
		assertEquals(16_000, ByteBuffer.wrap(body, riff + 24, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());
		assertEquals(36 + pcm.length, ByteBuffer.wrap(body, riff + 4, 4).order(ByteOrder.LITTLE_ENDIAN).getInt());

		assertEquals(Maps.empty(), run(owner, "transcribe", Maps.of("bytes", "AAAA", "mediaType", "image/png")),
			"not audio: passed through");
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("bytes", "AAAA"))).contains(SpeechAdapter.TYPE_REQUIRED));
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("bytes", "AAAA", "ref", save("both.ogg", VOICE, "audio/ogg"),
			"mediaType", "audio/ogg"))).contains(SpeechAdapter.ONE_SOURCE));
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("bytes", "not base64!", "mediaType", "audio/wav")))
			.contains(SpeechAdapter.INVALID_BYTES));
		assertTrue(failure(() -> run(owner, "transcribe", Maps.empty())).contains(SpeechAdapter.REF_REQUIRED));
		assertTrue(api.requests.isEmpty(), "nothing refused reached the provider");
	}

	@Test void liveDictationIsTheLocalEnginesAndOnlyItsCallerFeedsOne() throws Exception {
		assertTrue(failure(() -> run(owner, "listen", Maps.empty())).contains(SpeechAdapter.LIVE_UNAVAILABLE),
			"a provider elsewhere hears whole recordings only");
		assertTrue(failure(() -> run(owner, "hear", Maps.of("id", "someone-elses", "bytes", "AAAA")))
			.contains(SpeechAdapter.NO_DICTATION.formatted("someone-elses")));
		assertTrue(failure(() -> run(owner, "hear", Maps.empty())).contains(SpeechAdapter.ID_REQUIRED));
		assertTrue(api.requests.isEmpty(), "and no audio went anywhere");
	}

	@Test void speechIsStoredAsAVoiceNoteInTheCallersDrive() throws Exception {
		ACell spoken = run(owner, "speak", Maps.of("text", "Good morning", "voice", "nova", "speed", 1.25));
		String ref = RT.getIn(spoken, "ref").toString();
		assertTrue(ref.startsWith(MessagingMedia.ownerDirectory(owner, SpeechAdapter.DRIVE)), ref);
		assertTrue(ref.endsWith(".ogg"), ref);
		assertEquals("audio/ogg", RT.getIn(spoken, "mediaType").toString());
		assertEquals("nova", RT.getIn(spoken, "voice").toString());
		assertArrayEquals(FakeSpeechApi.SPEECH, engine.resolveContent(Strings.create(ref), RequestContext.of(owner))
			.content().getInputStream().readAllBytes());
		AMap<AString, ACell> sent = RT.castMap(JSON.parse(new String(api.take().body(), StandardCharsets.UTF_8)));
		assertEquals("Good morning", RT.getIn(sent, "input").toString());
		assertEquals("opus", RT.getIn(sent, "response_format").toString());
		assertEquals(SpeechAdapter.DEFAULT_SPEAK_MODEL, RT.getIn(sent, "model").toString());
		assertEquals(1.25, ((convex.core.data.prim.ANumeric) RT.getIn(sent, "speed")).doubleValue());

		ACell named = run(owner, "speak", Maps.of("text", "Again", "format", "wav", "fileName", "greeting.wav"));
		assertEquals("greeting.wav", RT.getIn(named, Fields.FILE_NAME).toString());
		assertEquals("audio/wav", RT.getIn(named, "mediaType").toString());
		assertEquals("greeting(1).wav", RT.getIn(run(owner, "speak", Maps.of("text", "Again", "format", "wav",
			"fileName", "greeting.wav")), Fields.FILE_NAME).toString(), "nothing is overwritten");

		assertTrue(failure(() -> run(owner, "speak", Maps.of("text", "x".repeat(SpeechAdapter.MAX_TEXT + 1)))).contains(SpeechAdapter.TEXT_REQUIRED));
		assertTrue(failure(() -> run(owner, "speak", Maps.of("text", "x", "fileName", "../escape.ogg"))).contains(MessagingMedia.INVALID_FILE_NAME));
	}

	@Test void speechSaidInlineIsStoredNowhereAndLeavesNoJob() throws Exception {
		RequestContext caller = RequestContext.of(owner);
		ACell said = engine.jobs().runOperation("v/ops/speech/say", Maps.of("text", "Good morning", "voice", "nova"), caller)
			.get(10, java.util.concurrent.TimeUnit.SECONDS);
		assertArrayEquals(FakeSpeechApi.SPEECH, java.util.Base64.getDecoder().decode(RT.getIn(said, "bytes").toString()), "the audio itself");
		assertEquals(FakeSpeechApi.SPEECH.length, ((convex.core.data.prim.CVMLong) RT.getIn(said, "size")).longValue());
		assertEquals("audio/ogg", RT.getIn(said, "mediaType").toString());
		assertEquals("nova", RT.getIn(said, "voice").toString());
		assertNull(RT.getIn(said, "ref"), "nothing was stored to refer to");
		assertEquals("Good morning", RT.getIn(JSON.parse(new String(api.take().body(), StandardCharsets.UTF_8)), "input").toString());
		assertEquals(0, engine.jobs().getJobs(caller).count(), "a read: no job record keeps the words or the audio");

		engine.jobs().runOperation("v/ops/speech/speak", Maps.of("text", "Good morning"), caller).get(10, java.util.concurrent.TimeUnit.SECONDS);
		assertEquals(1, engine.jobs().getJobs(caller).count(), "whereas speech stored as a file is recorded");

		assertTrue(failure(() -> run(owner, "say", Maps.of("text", "x".repeat(SpeechAdapter.MAX_TEXT + 1)))).contains(SpeechAdapter.TEXT_REQUIRED));
		assertTrue(failure(() -> run(owner, "say", Maps.of("text", "x", "format", "wma"))).contains(SpeechAdapter.INVALID_FORMAT));
	}

	@Test void eachDirectionHasItsOwnEngine(@org.junit.jupiter.api.io.TempDir java.nio.file.Path cache) throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(NativeLibraries.platform() != null, "sherpa-onnx has no libraries for this platform");
		String ref = save("both-ways.wav", SpeechAdapter.wav(new byte[3200], 16_000), "audio/wav");

		// What is said stays on this machine; a provider elsewhere speaks.
		engine.configureAdapter(SpeechAdapter.NAME, Maps.of("engine", "local", "speakEngine", "openai", "baseUrl", api.baseUrl(),
			"local", Maps.of("transcribeModel", "moonshine-tiny", "cacheDir", cache.toString())));
		var engines = RT.ensureVector(RT.getIn(run(owner, "engines", Maps.empty()), "engines"));
		assertEquals(2, engines.count());
		assertEquals(LocalSpeechEngine.NAME, RT.getIn(engines.get(0), "name").toString(), "the one that transcribes comes first");
		assertEquals(CVMBool.TRUE, RT.getIn(engines.get(0), "transcribes"));
		assertEquals(CVMBool.FALSE, RT.getIn(engines.get(0), "speaks"));
		assertEquals(OpenAiSpeechEngine.NAME, RT.getIn(engines.get(1), "name").toString());
		assertEquals(SpeechAdapter.DEFAULT_VOICE, RT.getIn(engines.get(1), "voice").toString());
		assertNull(RT.getIn(engines.get(1), "transcribeModel"), "it does not transcribe");
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref)))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "transcribed here");
		assertArrayEquals(FakeSpeechApi.SPEECH, java.util.Base64.getDecoder().decode(
			RT.getIn(run(owner, "say", Maps.of("text", "hi")), "bytes").toString()), "spoken there");
		assertEquals("/v1/audio/speech", api.take().path());
		assertTrue(api.requests.isEmpty(), "and no audio went to the provider");

		// And the other way about.
		engine.configureAdapter(SpeechAdapter.NAME, Maps.of("engine", "openai", "speakEngine", "local", "baseUrl", api.baseUrl(),
			"local", Maps.of("voice", "3", "cacheDir", cache.toString())));
		engines = RT.ensureVector(RT.getIn(run(owner, "engines", Maps.empty()), "engines"));
		assertEquals(OpenAiSpeechEngine.NAME, RT.getIn(engines.get(0), "name").toString());
		assertNull(RT.getIn(engines.get(0), "voice"), "it does not speak");
		AMap<AString, ACell> speaker = RT.castMap(engines.get(1));
		assertEquals(LocalSpeechEngine.NAME, RT.getIn(speaker, "name").toString());
		assertEquals(CVMBool.FALSE, speaker.get(Strings.create("transcribes")));
		assertEquals(SpeechModels.DEFAULT_VOICE, RT.getIn(speaker, "speakModel").toString());
		assertEquals("Apache-2.0", RT.getIn(speaker, "voiceModel", "licence").toString(), "the voice is credited");
		assertEquals("not downloaded", RT.getIn(speaker, "voiceState").toString());
		assertEquals("3", RT.getIn(speaker, "voice").toString());
		assertEquals("Hello world.", RT.getIn(run(owner, "transcribe", Maps.of("ref", ref)), "text").toString(), "transcribed there");
		api.take();
		assertTrue(failure(() -> run(owner, "say", Maps.of("text", "hi")))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "spoken here");
		assertTrue(failure(() -> run(owner, "prepare", Maps.of("for", "speak")))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "a voice is prepared on request");
		assertEquals(run(owner, "engines", Maps.empty()), run(owner, "prepare", Maps.empty()), "the provider needs no preparing to transcribe");
		assertTrue(failure(() -> run(owner, "prepare", Maps.of("for", "sing")))
			.contains(SpeechAdapter.INVALID_FOR));
		assertFalse(java.nio.file.Files.exists(cache.resolve("models")), "nothing was downloaded");
		assertTrue(api.requests.isEmpty(), "and no text went to the provider");
	}

	@Test void keysComeFromTheCallerTheOperatorOrNowhere() throws Exception {
		String ref = save("keys.ogg", VOICE, "audio/ogg");
		run(owner, "transcribe", Maps.of("ref", ref));
		assertNull(api.take().authorization(), "a local server is called without a key");
		AMap<AString, ACell> engines = RT.castMap(RT.ensureVector(RT.getIn(run(owner, "engines", Maps.empty()), "engines")).get(0));
		assertEquals(CVMBool.TRUE, engines.get(Strings.create("local")));
		assertEquals(CVMBool.FALSE, engines.get(Strings.create("keyed")));
		assertFalse(String.valueOf(engines).contains(api.baseUrl()), "no endpoint is disclosed");
		assertEquals(run(owner, "engines", Maps.empty()), run(owner, "prepare", Maps.empty()), "a remote engine needs no preparing");

		api.requireKey = true;
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref)))
			.contains(OpenAiSpeechEngine.KEY_REJECTED.formatted(401, SpeechAdapter.DEFAULT_KEY_NAME)));
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref, "apiKey", "s/MISSING")))
			.contains(SpeechAdapter.KEY_UNRESOLVED.formatted("s/MISSING")));
		engine.jobs().invokeOperation("v/ops/secret/set", Maps.of("name", "BROKEN", "value", "two\nlines"),
			RequestContext.of(owner)).awaitResult(10_000);
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref, "apiKey", "s/BROKEN")))
			.contains(Credentials.NOT_SENDABLE.formatted("'s/BROKEN'")));

		engine.jobs().invokeOperation("v/ops/secret/set", Maps.of("name", "SPEECH_KEY", "value", "operator-key"),
			engine.venueContext()).awaitResult(10_000);
		engine.configureAdapter(SpeechAdapter.NAME, Maps.of("baseUrl", api.baseUrl(), "apiKey", "s/SPEECH_KEY"));
		api.requests.clear();
		run(owner, "transcribe", Maps.of("ref", ref));
		assertEquals("Bearer operator-key", api.take().authorization(), "the operator's key serves every caller");
	}

	@Test void theLocalEngineIsChosenByConfigAndReportsWhyItIsNotReady(@org.junit.jupiter.api.io.TempDir java.nio.file.Path cache) throws Exception {
		org.junit.jupiter.api.Assumptions.assumeTrue(NativeLibraries.platform() != null, "sherpa-onnx has no libraries for this platform");
		engine.configureAdapter(SpeechAdapter.NAME, Maps.of("engine", "local",
			"local", Maps.of("transcribeModel", "moonshine-tiny", "cacheDir", cache.toString())));
		AMap<AString, ACell> status = RT.castMap(RT.ensureVector(RT.getIn(run(owner, "engines", Maps.empty()), "engines")).get(0));
		assertEquals(LocalSpeechEngine.NAME, RT.getIn(status, "name").toString());
		assertEquals(CVMBool.TRUE, status.get(Strings.create("local")));
		assertEquals("moonshine-tiny", RT.getIn(status, "model", "id").toString());
		assertEquals("MIT, Useful Sensors", RT.getIn(status, "model", "licence").toString(), "the model is credited");
		assertEquals("not downloaded", RT.getIn(status, "state").toString());
		assertNotNull(status.get(Strings.create("nativeAccess")));
		assertFalse(String.valueOf(status).contains(cache.toString()), "no paths are disclosed");

		String ref = save("local.wav", SpeechAdapter.wav(new byte[3200], 16_000), "audio/wav");
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref)))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "the libraries are named before any model is fetched");
		assertTrue(failure(() -> run(owner, "prepare", Maps.empty()))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "and preparing says the same");
		assertTrue(failure(() -> run(owner, "listen", Maps.empty()))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "as does listening");
		assertFalse(java.nio.file.Files.exists(cache.resolve("models")), "nothing was downloaded");
		assertTrue(api.requests.isEmpty(), "and no audio left for a provider");
		assertEquals(CVMBool.TRUE, status.get(Strings.create("speaks")), "the local engine speaks too, unless told otherwise");
		assertEquals(SpeechModels.DEFAULT_VOICE, RT.getIn(status, "speakModel").toString());
		assertEquals(SpeechAdapter.DEFAULT_LOCAL_VOICE, RT.getIn(status, "voice").toString());
		assertTrue(failure(() -> run(owner, "say", Maps.of("text", "hello")))
			.contains(LocalSpeechEngine.NOT_READY.formatted(NativeLibraries.NOT_INSTALLED)), "speaking needs the libraries as well");
		assertTrue(failure(() -> run(owner, "say", Maps.of("text", "hello", "format", "opus"))).contains(LocalSpeechEngine.WAV_ONLY));
		assertFalse(java.nio.file.Files.exists(cache.resolve("models")), "and still nothing was downloaded");
		assertTrue(failure(() -> run(owner, "transcribe", Maps.of("ref", ref, "model", "parakeet-tdt-v3")))
			.contains(LocalSpeechEngine.OTHER_MODEL.formatted("moonshine-tiny")), "a caller cannot make the venue fetch another model");

		for (var bad : new Object[][] {
				{Maps.of("engine", "whisper"), SpeechAdapter.INVALID_ENGINE},
				{Maps.of("speakEngine", "whisper"), SpeechAdapter.INVALID_SPEAK_ENGINE},
				{Maps.of("engine", "local", "local", Maps.of("speakModel", "kokoro")), SpeechAdapter.UNKNOWN_VOICE_MODEL.formatted(
					SpeechModels.VOICES.stream().map(SpeechModels.Model::id).toList())},
				{Maps.of("engine", "local", "local", Maps.of("voice", "alloy")), SpeechAdapter.INVALID_LOCAL_VOICE},
				{Maps.of("engine", "local", "local", Maps.of("transcribeModel", "large")), SpeechAdapter.UNKNOWN_MODEL.formatted(
					SpeechModels.ALL.stream().map(SpeechModels.Model::id).toList())},
				{Maps.of("engine", "local", "local", Maps.of("threads", 0)), SpeechAdapter.INVALID_THREADS},
				{Maps.of("engine", "local", "local", Maps.of("prefetch", "yes")), SpeechAdapter.INVALID_FLAG.formatted("prefetch")}}) {
			AMap<AString, ACell> config = RT.castMap((ACell) bad[0]);
			assertEquals(bad[1], assertThrows(ConfigurationException.class, () -> new SpeechAdapter().configure(config, true)).getMessage());
		}
		assertEquals("adapters.speech.local: " + SettingPaths.UNKNOWN.formatted("1 of 1 by name", "", "cacheDir, fetchNatives, nativePath, prefetch, speakModel, threads, transcribeModel, voice"),
			assertThrows(ConfigurationException.class, () -> new SpeechAdapter().configure(
			RT.castMap(Maps.of("engine", "local", "local", Maps.of("mystery", 1))), true)).getMessage());
		assertEquals(SpeechAdapter.INVALID_NATIVE_PATH, assertThrows(ConfigurationException.class,
			() -> new SpeechAdapter().configure(RT.castMap(Maps.of("engine", "local", "local",
				Maps.of("nativePath", "bad\0path"))), true)).getMessage());
	}

	@Test void unsafeSettingsAreRefused() {
		for (var bad : new Object[][] {
				{Maps.of("baseUrl", "http://speech.example/v1"), SpeechAdapter.INVALID_BASE_URL},
				{Maps.of("baseUrl", "https://user@speech.example/v1"), SpeechAdapter.INVALID_BASE_URL},
				{Maps.of("apiKey", "sk-raw-key"), SpeechAdapter.INVALID_SECRET_REF.formatted("adapters.speech.apiKey")},
				{Maps.of("keyName", "../X"), SpeechAdapter.INVALID_KEY_NAME},
				{Maps.of("timeoutMillis", 5), SpeechAdapter.INVALID_TIMEOUT}}) {
			AMap<AString, ACell> config = RT.castMap((ACell) bad[0]);
			assertEquals(bad[1], assertThrows(ConfigurationException.class, () -> new SpeechAdapter().configure(config, true)).getMessage());
		}
		assertThrows(ConfigurationException.class, () -> new SpeechAdapter().configure(RT.castMap(Maps.of("mystery", 1)), true));
		assertDoesNotThrow(() -> new SpeechAdapter().configure(RT.castMap(Maps.of("baseUrl", "http://localhost:8000/v1/")), true),
			"a local server over plain HTTP is fine");
	}

	private static String failure(org.junit.jupiter.api.function.Executable action) {
		Exception e = assertThrows(Exception.class, action);
		StringBuilder messages = new StringBuilder();
		for (Throwable t = e; t != null; t = t.getCause()) messages.append(t.getMessage()).append(" | ");
		return messages.toString();
	}
}
