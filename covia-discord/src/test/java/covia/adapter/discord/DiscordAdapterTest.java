package covia.adapter.discord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import convex.core.data.ACell;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.lang.RT;
import covia.adapter.messaging.MessagingText;
import covia.api.Fields;
import covia.grid.Job;
import covia.grid.Status;
import covia.venue.Agent;
import covia.venue.Config;
import covia.venue.Engine;
import covia.venue.RequestContext;
import covia.test.IntegrationTest;

/**
 * Discord bots against a venue engine, a fake Discord REST API and a fake
 * gateway. The module's helpers, called directly, are in {@link DiscordHelpersTest}.
 */
@IntegrationTest
@Execution(ExecutionMode.SAME_THREAD)
class DiscordAdapterTest {
	private static final AString OWNER=Strings.create("did:test:discord:owner"),OTHER=Strings.create("did:test:discord:other");
	private static Engine engine;private static DiscordAdapter adapter;private static FakeGatewayHub gateway;private static FakeDiscordAPI api;

	@BeforeAll static void boot() throws Exception {
		api=new FakeDiscordAPI();gateway=new FakeGatewayHub();
		AMap<AString,ACell> config=Maps.of(Config.USERS,Maps.of(Config.AUTO_CREATE,true),Config.ADAPTERS,Maps.of("http",Maps.of("allowedHosts",Vectors.of("127.0.0.1")),"discord",Maps.of(
			"apiUrl",api.url(),"bots",Maps.of("echo",Maps.of("token","literal-test-token","user",OWNER,"operation","v/test/ops/echo","allow",Vectors.of("alice"))))));
		engine=Engine.createTemp(config);adapter=new DiscordAdapter();adapter.gatewayFactory=gateway;adapter.retryMillis=50;engine.registerAdapter(adapter);Engine.addDemoAssets(engine);
		awaitRunning();
	}
	@AfterAll static void close(){if(engine!=null)engine.close();if(api!=null)api.close();}
	@BeforeEach void clearRequests(){api.requests.clear();}

	@Test void aBotThatIsNotRunningSaysWhetherItIsStillStarting(){
		// A runner not yet started is STARTING; once stopped it is unavailable and stays so.
		BotRunner idle=new BotRunner(adapter,BotSpec.parse("idle",Maps.of("token","idle-token","user",OWNER,"operation","v/test/ops/echo","allow",Vectors.of("alice")),false),
			api.url(),covia.adapter.messaging.MessagingBot.Managed.CONFIG);
		assertThrows(covia.exception.StillStartingException.class,()->idle.call("GET","/users/@me",null));
		idle.stop();
		var stopped=assertThrows(covia.exception.UnavailableException.class,()->idle.call("GET","/users/@me",null));
		assertFalse(stopped instanceof covia.exception.StillStartingException,stopped.getMessage());
	}

	@Test void preparedEngineDefersGatewayUntilActivation() throws Exception {
		var key=convex.core.crypto.AKeyPair.generate();
		AMap<AString,ACell> settings=Maps.of("apiUrl",api.url(),"bots",Maps.of("startup",
			Maps.of("token","startup-token","user",OWNER,"operation","v/test/ops/echo","allow",Vectors.of("alice"))));
		Engine prepared=covia.venue.TestEngine.application().mount(key,
			Maps.of(Config.ADAPTERS,Maps.of("discord",settings))).prepare();
		FakeGatewayHub isolatedGateway=new FakeGatewayHub();
		try {
			DiscordAdapter deferred=new DiscordAdapter();
			deferred.gatewayFactory=isolatedGateway;
			prepared.registerAdapter(deferred);
			prepared.configureAdapter("discord",settings);
			Engine.addDemoAssets(prepared);
			assertNull(deferred.runnerForTest("startup"));
			assertTrue(isolatedGateway.sinks.isEmpty());
			prepared.start();
			for(int i=0;i<100&&!isolatedGateway.sinks.containsKey("startup-token");i++)Thread.sleep(20);
			assertTrue(isolatedGateway.sinks.containsKey("startup-token"),"prepared gateway did not activate");
		} finally {
			prepared.close();
		}
	}

	@Test void inboundAccessAndGuildMentionsAreFailClosed() throws Exception {
		gateway.emit(message("1","chan-dm","alice","hello discord",true,false));
		Request sent=api.requests.poll(10,TimeUnit.SECONDS);assertNotNull(sent);assertEquals("/api/v10/channels/chan-dm/messages",sent.path());assertTrue(sent.body().contains("hello discord"));

		gateway.emit(message("2","guild-channel","alice","ignored",false,false));
		assertEquals(null,api.requests.poll(400,TimeUnit.MILLISECONDS),"guild messages require a mention by default");
		gateway.emit(message("3","guild-channel","mallory","<@999> denied",false,true));
		assertEquals(null,api.requests.poll(400,TimeUnit.MILLISECONDS),"disallowed guild users get no response");
		gateway.emit(message("4","guild-channel","alice","<@999> addressed",false,true));
		Request guild=api.requests.poll(10,TimeUnit.SECONDS);assertNotNull(guild);assertTrue(guild.body().contains("addressed"));assertFalse(guild.body().contains("&lt;@999&gt;"));
	}

	@Test void outboundSendSplitsAndUsesBotAuthorization(){
		String content="x".repeat(2001);ACell result=run(OWNER,"v/ops/discord/send",Maps.of("channel_id","out","content",content,"reply_to","55"));assertNotNull(result);
		Request first=take(),second=take();assertEquals("Bot literal-test-token",first.authorization());assertTrue(first.body().contains("message_reference"));assertFalse(second.body().contains("message_reference"));
		assertTrue(first.body().length()>second.body().length());
	}

	@Test void arbitraryCallIsCapabilityGatedAndManagedRoutesAreRefused(){
		ACell result=run(OWNER,"v/ops/discord/call",Maps.of("method","GET","route","/channels/123"));assertNotNull(result);assertEquals("GET",take().method());
		assertFailed(OTHER,"v/ops/discord/send",Maps.of("bot","echo","channel_id","x","content","no"));
		assertFailed(OWNER,"v/ops/discord/call",Maps.of("method","GET","route","/gateway/bot"));
	}

	@Test void catalogStatusSkillAndTemplateAreInstalled(){
		ACell status=run(OWNER,"v/ops/discord/bots",Maps.empty());assertTrue(status.toString().contains("RUNNING"));assertFalse(status.toString().contains("literal-test-token"));
		assertEquals(Vectors.of("alice"),RT.getIn(RT.getIn(status,"bots",0),"allow"),"the owner sees who may message the bot");
		ACell skill=engine.resolvePath(Strings.create("v/skills/adapters/discord"),engine.venueContext());assertNotNull(skill);
		assertTrue(String.valueOf(RT.getIn(skill,"skill","tools")).contains("v/ops/discord/send"),"the module's own skill, not the venue's Discord connection skill (#510)");
		ACell template=engine.resolvePath(Strings.create("v/agents/templates/discord"),engine.venueContext());assertNotNull(template);
		ACell cfg=RT.getIn(template,"agent","config");
		assertEquals(Vectors.of((ACell)Strings.create("w/skills"),Strings.create("v/skills/root")),RT.getIn(cfg,"skillsets"));
		assertNull(RT.getIn(cfg,"skills"));
		assertEquals(List.of("abc","def"),MessagingText.split("abc def",3));
	}

	@Test void storedTokenWorksWithOrWithoutItsScheme() throws Exception {
		run(OWNER,"v/ops/secret/set",Maps.of("name","DISCORD_HEADER_FORM","value","Bot header-form-token"));
		run(OWNER,"v/ops/discord/create",Maps.of("name","header-form","token","s/DISCORD_HEADER_FORM","operation","v/test/ops/echo","open",true));
		run(OWNER,"v/ops/secret/set",Maps.of("name","DISCORD_BARE_FORM","value","bare-form-token"));
		run(OWNER,"v/ops/discord/create",Maps.of("name","bare-form","token","s/DISCORD_BARE_FORM","operation","v/test/ops/echo","open",true));
		try{
			gateway.awaitConnected("header-form-token");
			gateway.awaitConnected("bare-form-token");
			assertFalse(gateway.sinks.containsKey("Bot header-form-token"),"the Gateway gets the bare token");
			run(OWNER,"v/ops/discord/send",Maps.of("bot","header-form","channel_id","out","content","hi"));
			assertEquals("Bot header-form-token",take().authorization(),"REST calls carry the scheme once");
			run(OWNER,"v/ops/discord/send",Maps.of("bot","bare-form","channel_id","out","content","hi"));
			assertEquals("Bot bare-form-token",take().authorization());
		}finally{
			run(OWNER,"v/ops/discord/delete",Maps.of("name","header-form"));
			run(OWNER,"v/ops/discord/delete",Maps.of("name","bare-form"));
		}
	}

	@Test void runtimeBotsRequireSecretReferencesAndCanBeDeleted() throws Exception {
		assertFailed(OWNER,"v/ops/discord/create",Maps.of("name","bad","token","literal","operation","v/test/ops/echo"));
		run(OWNER,"v/ops/secret/set",Maps.of("name","DISCORD_CREATED","value","created-token"));
		run(OWNER,"v/ops/discord/create",Maps.of("name","created","token","s/DISCORD_CREATED","operation","v/test/ops/echo","open",true));
		gateway.awaitConnected("created-token");
		String recordPath=adapter.userStatePath(OWNER,"bots/created");
		ACell record=adapter.state().read(recordPath);
		assertNotNull(record);assertEquals(Strings.create("s/DISCORD_CREATED"),RT.getIn(record,"token"));assertEquals(null,RT.getIn(record,"user"));
		assertEquals(null,engine.resolvePath(Strings.create("w/adapters/discord/"+recordPath),RequestContext.of(OWNER)));
		adapter.forgetForTest(OWNER,"created");assertEquals(null,adapter.runnerForTest(OWNER,"created"));
		adapter.rearmForTest();assertNotNull(adapter.runnerForTest(OWNER,"created"));
		ACell deleted=run(OWNER,"v/ops/discord/delete",Maps.of("name","created"));assertEquals(CVMBool.TRUE,RT.getIn(deleted,"deleted"));
		assertFalse(gateway.sinks.containsKey("created-token"));
		assertEquals(null,adapter.state().read(recordPath));
	}

	@Test void disablingClosesEveryGatewayUntilEnabled() throws Exception {
		run(OWNER,"v/ops/secret/set",Maps.of("name","DISCORD_PAUSED","value","paused-token"));
		run(OWNER,"v/ops/discord/create",Maps.of("name","paused","token","s/DISCORD_PAUSED","operation","v/test/ops/echo","open",true));
		gateway.awaitConnected("paused-token");
		try {
			engine.disableAdapter(DiscordAdapter.NAME);
			assertFalse(gateway.sinks.containsKey("literal-test-token"),"the configured bot's gateway closes");
			assertFalse(gateway.sinks.containsKey("paused-token"),"and so does a runtime bot's");
			assertNull(adapter.runnerForTest("echo"));
		} finally {
			engine.enableAdapter(DiscordAdapter.NAME);
			awaitRunning();
		}
		gateway.awaitConnected("paused-token");
		gateway.emit(message("5","chan-dm","alice","back again",true,false));
		assertTrue(take().body().contains("back again"));
		run(OWNER,"v/ops/discord/delete",Maps.of("name","paused"));
	}

	@Test void stoppingABotWhileItConnectsDoesNotWaitForTheConnection() throws Exception {
		gateway.held.add("held-token");
		BotRunner connecting=new BotRunner(adapter,BotSpec.parse("held",Maps.of("token","held-token","user",OWNER,"operation","v/test/ops/echo","allow",Vectors.of("alice")),false),
			api.url(),covia.adapter.messaging.MessagingBot.Managed.CONFIG);
		try {
			connecting.start();
			assertEquals("held-token",gateway.holding.poll(10,TimeUnit.SECONDS),"the bot is connecting");
			java.util.concurrent.CompletableFuture.runAsync(connecting::stop).get(5,TimeUnit.SECONDS);
			assertTrue(connecting.status().toString().contains("STOPPED"));
			assertFalse(gateway.sinks.containsKey("held-token"));
		} finally {
			gateway.released.countDown();
		}
	}

	@Test void localAgentAcceptsAnotherMessageWhileThinking() throws Exception {
		var response = new java.util.concurrent.CompletableFuture<ACell>();
		var entered = new java.util.concurrent.CountDownLatch(1);
		engine.registerAdapter(new covia.adapter.AAdapter() {
			@Override public String getName() { return "discord-held"; }
			@Override public String getDescription() { return "Held model"; }
			@Override protected void installAssets() { installAsset("discord-held/llm", Maps.of("operation", Maps.of("adapter", "discord-held:llm"))); }
			@Override public java.util.concurrent.CompletableFuture<ACell> invokeFuture(RequestContext ctx, AMap<AString,ACell> meta, ACell input) {
				entered.countDown(); return response;
			}
		});
		run(OWNER,"v/ops/agent/create",Maps.of(Fields.AGENT_ID,"discord-agent",Fields.CONFIG,
			Maps.of(Fields.OPERATION,"v/ops/llmagent/chat","llmOperation","v/ops/discord-held/llm","caps","unrestricted")));
		run(OWNER,"v/ops/secret/set",Maps.of("name","DISCORD_AGENT","value","agent-token"));
		try {
			run(OWNER,"v/ops/discord/create",Maps.of("name","agent-bot","token","s/DISCORD_AGENT","agent","discord-agent","allow",Vectors.of("alice")));
			gateway.awaitConnected("agent-token");
			var sink=gateway.sinks.get("agent-token"); assertNotNull(sink);
			sink.accept(message("first","agent-channel","alice","first input",true,false));
			assertTrue(entered.await(10,TimeUnit.SECONDS));
			var agent=engine.getVenueState().users().user(OWNER).agent("discord-agent");
			var sid=agent.getSessions().entryAt(0).getKey();
			sink.accept(message("second","agent-channel","alice","second input",true,false));
			long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(8);
			while(!agent.session(sid).pending().toString().contains("second input")&&System.nanoTime()<deadline) Thread.sleep(10);
			assertTrue(agent.session(sid).pending().toString().contains("second input"));
			assertEquals(1,agent.getSessions().count());
			assertFalse(response.isDone());
			assertTrue(api.requests.isEmpty());
			run(OWNER,"v/ops/discord/delete",Maps.of("name","agent-bot"));
			response.complete(Maps.of("role","assistant","content","late reply"));
			assertNull(api.requests.poll(300,TimeUnit.MILLISECONDS),"stopped bindings must not send late replies");
		} finally {
			response.complete(Maps.of("role","assistant","content","cleanup"));
			if(adapter.runnerForTest(OWNER,"agent-bot")!=null) run(OWNER,"v/ops/discord/delete",Maps.of("name","agent-bot"));
		}
	}

	private static InboundMessage message(String id,String channel,String username,String text,boolean dm,boolean mention){return new InboundMessage(id,channel,dm?"PRIVATE":"TEXT",dm?username:"general",dm?null:"guild-1",dm?null:"Test Guild","42",username,username,text,dm,mention,Vectors.empty());}
	private static void awaitRunning() throws Exception {for(int i=0;i<100;i++){BotRunner r=adapter.runnerForTest("echo");if(r!=null&&r.status().toString().contains("RUNNING"))return;Thread.sleep(20);}throw new AssertionError("bot did not start");}
	private static ACell run(AString user,String op,AMap<AString,ACell> in){Job j=engine.jobs().invokeOperation(op,in,RequestContext.of(user));ACell out=j.awaitResult(20_000);if(j.getStatus()!=Status.COMPLETE)throw new AssertionError(op+" failed: "+j.getErrorMessage());return RT.cvm(out);}
	private static void assertFailed(AString user,String op,AMap<AString,ACell> in){Job j=engine.jobs().invokeOperation(op,in,RequestContext.of(user));try{j.awaitResult(20_000);}catch(RuntimeException expected){}assertTrue(j.getStatus()==Status.FAILED||j.getStatus()==Status.REJECTED,j.getStatus()+": "+j.getErrorMessage());}
	private static Request take(){try{Request r=api.requests.poll(10,TimeUnit.SECONDS);assertNotNull(r);return r;}catch(InterruptedException e){throw new AssertionError(e);}}

	private static final class FakeGatewayHub implements DiscordGateway.Factory {
		final ConcurrentHashMap<String,Consumer<InboundMessage>> sinks=new ConcurrentHashMap<>();
		/** Tokens whose connection never becomes ready, as when Discord is unreachable, until {@link #released}. */
		final java.util.Set<String> held=ConcurrentHashMap.newKeySet();final BlockingQueue<String> holding=new LinkedBlockingQueue<>();final java.util.concurrent.CountDownLatch released=new java.util.concurrent.CountDownLatch(1);
		@Override public DiscordGateway connect(String token,Consumer<InboundMessage> messages, java.util.function.BiConsumer<String, String> authorize) throws InterruptedException {
			if(held.contains(token)){holding.add(token);released.await();throw new IllegalStateException("released");}
			synchronized(this){sinks.put(token,messages);notifyAll();}
			return new DiscordGateway(){public String botId(){return "999";}public String username(){return "covia-test";}public void close(){sinks.remove(token,messages);}};}
		synchronized void awaitConnected(String token) throws InterruptedException {
			long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
			while(!sinks.containsKey(token)){long left=end-System.nanoTime();if(left<=0)throw new AssertionError(token+" did not connect");TimeUnit.NANOSECONDS.timedWait(this,left);}
		}
		void emit(InboundMessage m){Consumer<InboundMessage> s=sinks.get("literal-test-token");if(s==null)throw new AssertionError("not connected");s.accept(m);}
	}
	private record Request(String method,String path,String authorization,String body){}
	private static final class FakeDiscordAPI implements AutoCloseable {
		final HttpServer server;final BlockingQueue<Request> requests=new LinkedBlockingQueue<>();
		FakeDiscordAPI() throws IOException {server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/api/v10",this::handle);server.start();}
		String url(){return "http://127.0.0.1:"+server.getAddress().getPort()+"/api/v10";}
		void handle(HttpExchange x)throws IOException{String body=new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8);requests.add(new Request(x.getRequestMethod(),x.getRequestURI().getPath(),x.getRequestHeaders().getFirst("Authorization"),body));byte[] out=("{\"id\":\"sent-1\",\"channel_id\":\"x\",\"content\":"+(body.isBlank()?"\"\"":extractContent(body))+"}").getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type","application/json");x.sendResponseHeaders(200,out.length);x.getResponseBody().write(out);x.close();}
		private static String extractContent(String body){int i=body.indexOf("\"content\"");if(i<0)return "\"\"";int c=body.indexOf(':',i),q=body.indexOf('"',c),end=q+1;boolean esc=false;for(;end<body.length();end++){char ch=body.charAt(end);if(ch=='"'&&!esc)break;esc=ch=='\\'&&!esc;if(ch!='\\')esc=false;}return body.substring(q,Math.min(body.length(),end+1));}
		@Override public void close(){server.stop(0);}
	}
}
