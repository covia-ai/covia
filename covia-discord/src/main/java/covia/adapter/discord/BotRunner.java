package covia.adapter.discord;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import convex.core.data.ACell;
import convex.core.data.AVector;
import convex.core.data.AMap;
import convex.core.data.AString;
import convex.core.data.Maps;
import convex.core.data.Strings;
import convex.core.data.Vectors;
import convex.core.data.prim.CVMBool;
import convex.core.data.prim.CVMLong;
import convex.core.lang.RT;
import convex.core.util.JSON;
import covia.adapter.AAdapter;
import covia.adapter.messaging.ChannelAuthentication;
import covia.adapter.messaging.ChannelAuthentication.Channel;
import covia.adapter.messaging.MessagingBot;
import covia.adapter.messaging.MessagingText;
import covia.adapter.messaging.ConversationRouter;
import covia.adapter.messaging.ConversationSessions;
import covia.api.Fields;
import covia.exception.CoviaException;
import covia.exception.FaultException;
import covia.exception.InvalidInputException;
import covia.exception.JobFailedException;
import covia.exception.ResponseException;
import covia.exception.StillStartingException;
import covia.exception.UnavailableException;
import covia.venue.Engine;

/** Live Gateway/REST side of one Discord bot. */
final class BotRunner implements MessagingBot<BotSpec> {
	private static final Logger log=LoggerFactory.getLogger(BotRunner.class);
	static final int MAX_MESSAGE_LENGTH=2000;
	static final AString K_STATE=Strings.intern("state"),K_USERNAME=Strings.intern("username"),K_BOT_ID=Strings.intern("bot_id"),K_TARGET=Strings.intern("target"),K_RECEIVED=Strings.intern("received"),K_SENT=Strings.intern("sent"),K_FAILED=Strings.intern("failed"),K_MANAGED=Strings.intern("managed");
	private static final AString K_BOT=Strings.intern("bot"),K_FROM=Strings.intern("from"),K_GUILD=Strings.intern("guild"),K_CHANNEL_ID=Strings.intern("channel_id"),K_NAME=Strings.intern("name"),K_ID=Strings.intern("id"),K_ATTACHMENTS=Strings.intern("attachments");
	enum State {STARTING,PENDING,RUNNING,STOPPED}
	/** A REST call while the bot's first start is in flight; the bot's name follows. */
	static final String BOT_STARTING="Discord bot '%s' is starting; try again shortly";
	/** A REST call while the bot retries a failed start; its name, then why. */
	static final String BOT_PENDING="Discord bot '%s' is not running (%s); it keeps retrying";
	/** A REST call to a stopped bot; its name follows. */
	static final String BOT_STOPPED="Discord bot '%s' is stopped";
	/** Why the bot cannot call the REST API now. */
	private UnavailableException notRunning(){
		if(stopped)return new UnavailableException(BOT_STOPPED.formatted(spec.name()));
		return switch(state){
			case STARTING->new StillStartingException(BOT_STARTING.formatted(spec.name()));
			case PENDING->new UnavailableException(BOT_PENDING.formatted(spec.name(),error));
			default->new UnavailableException(BOT_STOPPED.formatted(spec.name()));
		};
	}
	/** Shared by every bot: each HttpClient holds a selector thread for its lifetime. */
	private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20)).executor(AAdapter.VIRTUAL_EXECUTOR).build();
	private final DiscordAdapter adapter;
	final BotSpec spec;final String apiUrl;final Managed managed;
	private volatile DiscordGateway gateway;private volatile HttpClient http;private volatile String token,username,botId,error;private volatile State state=State.STARTING;private volatile boolean stopped;private volatile ScheduledFuture<?> retry;
	/** The thread of a start attempt while it connects, for {@link #stop()} to interrupt: the connection waits for Discord without a time limit. */
	private volatile Thread starting;
	private final AtomicLong received=new AtomicLong(),sent=new AtomicLong(),failed=new AtomicLong();

	private final ConversationRouter conversations;

	BotRunner(DiscordAdapter adapter,BotSpec spec,String apiUrl,Managed managed,AString creator){this.adapter=adapter;this.spec=spec;this.apiUrl=apiUrl;this.managed=managed;conversations=new ConversationRouter(adapter.engine,spec,creator,new ConversationSessions(adapter.state(spec.userDID(adapter.engine)),sessionsRelativePath(),this,()->!stopped&&adapter.isActive()));}
	@Override public ConversationRouter router(){return conversations;}
	@Override public BotSpec spec(){return spec;}
	@Override public Managed managed(){return managed;}
	@Override public void start(){AAdapter.VIRTUAL_EXECUTOR.execute(this::tryStart);}
	private synchronized void tryStart(){
		if(stopped||state==State.RUNNING)return;String tok;
		try{tok=adapter.resolveToken(this);}catch(RuntimeException e){pending("token resolution failed: "+e.getMessage());return;}
		if(tok==null){pending("token secret "+spec.tokenRef()+" not found");return;}
		DiscordGateway candidate;
		// Published before checking stopped, so stop() either sees this attempt or the attempt sees it stopped.
		starting=Thread.currentThread();
		try{if(stopped)return;candidate=adapter.gatewayFactory.connect(tok,this::receive,(method,url)->adapter.requireOutboundHttp(this,method,url));}
		catch(Exception|LinkageError e){if(!stopped)pending("Discord Gateway connection failed: "+concise(e));return;}
		finally{starting=null;}
		if(stopped){candidate.close();return;}
		gateway=candidate;token=tok;username=candidate.username();botId=candidate.botId();http=HTTP;error=null;state=State.RUNNING;
		log.info("Discord bot '{}' (@{}) running as {} -> {}",spec.name(),username,spec.userRef(),spec.target());
	}
	private void pending(String why){state=State.PENDING;error=why;log.warn("Discord bot '{}' not started: {} (will retry)",spec.name(),why);
		// Each attempt blocks on the network, so it runs on a thread of its own; the adapter's one retry thread only schedules it.
		retry=adapter.scheduleRetry(this::start,adapter.retryMillis);}
	@Override public void stop(){
		stopped=true;
		// A start attempt holds the runner's lock while it connects: interrupt it so it gives up now.
		Thread attempt=starting;if(attempt!=null)attempt.interrupt();
		synchronized(this){if(retry!=null)retry.cancel(false);DiscordGateway g=gateway;gateway=null;token=null;http=null;if(g!=null)try{g.close();}catch(RuntimeException e){log.debug("Discord Gateway close failed",e);}state=State.STOPPED;}
	}
	@Override public AMap<AString,ACell> status(){AMap<AString,ACell> m=Maps.of(Fields.NAME,Strings.create(spec.name()),BotSpec.K_USER,Strings.create(spec.userRef()),K_TARGET,Strings.create(spec.target()),K_STATE,Strings.create(state.name()),K_MANAGED,Strings.create(managed.name().toLowerCase(Locale.ROOT)),K_RECEIVED,CVMLong.create(received.get()),K_SENT,CVMLong.create(sent.get()),K_FAILED,CVMLong.create(failed.get()));if(username!=null)m=m.assoc(K_USERNAME,Strings.create(username));if(botId!=null)m=m.assoc(K_BOT_ID,Strings.create(botId));if(error!=null)m=m.assoc(Fields.ERROR,Strings.create(error));
		// Who may message the bot: ids, then usernames, as the spec matches them.
		AVector<ACell> allow=Vectors.empty();for(String id:spec.allowIds())allow=allow.conj(Strings.create(id));for(String n:spec.allowNames())allow=allow.conj(Strings.create(n));
		return m.assoc(BotSpec.K_ALLOW,allow);}

	private void receive(InboundMessage m){
		if(stopped||!adapter.isActive())return;received.incrementAndGet();
		if(!spec.allows(m.authorId(),m.username())){log.info("Discord bot '{}': unauthorised message {} from {}",spec.name(),m.id(),m.authorId());if(m.direct())sendQuietly(m.channelId(),"Not authorised to use this bot. Your Discord user id is "+m.authorId(),m.id());return;}
		if(!m.direct()&&spec.mentionOnly()&&!m.mentionedBot())return;
		String text=stripMention(m.content());if(command(m,text))return;if(text==null||text.isBlank())return;
		enqueue(m.channelId(),()->{if(spec.routesToAgent())respondAgent(m,text);else respondOperation(m);});
	}
	private boolean command(InboundMessage m,String text){String cmd=text==null?"":text.strip().toLowerCase(Locale.ROOT);switch(cmd){case "!id","/id"->sendQuietly(m.channelId(),"Channel id: "+m.channelId()+"\nYour Discord user id: "+m.authorId(),m.id());case "!start","/start","!help","/help"->sendQuietly(m.channelId(),greeting(),m.id());case "!new","/new"->{if(spec.routesToAgent()){enqueue(m.channelId(),()->{conversations.reset(m.channelId());sendQuietly(m.channelId(),"Started a new conversation.",m.id());});}else sendQuietly(m.channelId(),"This bot has no conversation state.",m.id());}default->{return false;}}return true;}
	private String greeting(){if(spec.greeting()!=null)return spec.greeting();return spec.routesToAgent()?"Connected to agent '"+spec.agent()+"'. Send a message to talk; !new starts a fresh conversation.":"Messages are handled by "+spec.operation()+".";}
	private String stripMention(String text){if(text==null)return "";if(botId!=null){text=text.replace("<@"+botId+">","").replace("<@!"+botId+">","");}return text.trim();}
	private void enqueue(String id,Runnable work){conversations.enqueue(id,work);}
	private void respondAgent(InboundMessage m,String text) {
		try {
			if (stopped || !adapter.isActive()) return;
			Channel channel = channel(m);
			if (conversations.supportsSessionDelivery(channel)) {
				// Gateway delivery has no durable receipt yet. Still commit the
				// input and session mapping together and release the intake queue.
				var job = conversations.deliver(m.channelId(), agentMessage(m,text), channel, (draft,sid,jid) -> true);
				ConversationRouter.onResponse(job, response -> {
					String reply = ConversationRouter.responseText(response);
					if (!stopped && adapter.isActive() && reply != null) send(m.channelId(),reply,m.id());
				}, t -> agentFailure(m,t));
			} else {
				String reply = ConversationRouter.responseText(conversations.chat(m.channelId(),agentMessage(m,text),channel));
				if (!stopped && adapter.isActive() && reply != null) send(m.channelId(),reply,m.id());
			}
		} catch (Throwable t) { agentFailure(m,t); }
	}
	private void agentFailure(InboundMessage m,Throwable t) {
		if (stopped || !adapter.isActive()) return;
		failed.incrementAndGet();logFailure("failed to respond",m,t);sendQuietly(m.channelId(),"⚠️ "+concise(t),m.id());
	}
	private void respondOperation(InboundMessage m){try{ACell result=conversations.runOperation(spec.operation(),messageRecord(m),channel(m));String reply=conversations.operationReply(result);if(reply!=null)send(m.channelId(),reply,m.id());}catch(Throwable t){failed.incrementAndGet();logFailure("handler failed",m,t);sendQuietly(m.channelId(),"⚠️ "+concise(t),m.id());}}

	AMap<AString,ACell> messageRecord(InboundMessage m){AMap<AString,ACell> out=Maps.of(K_BOT,Strings.create(spec.name()),K_ID,Strings.create(m.id()),K_CHANNEL_ID,Strings.create(m.channelId()),Strings.intern("channel_type"),Strings.create(m.channelType()),K_FROM,userRecord(m),Fields.TEXT,Strings.create(m.content()==null?"":m.content()),K_ATTACHMENTS,m.attachments());if(m.channelName()!=null)out=out.assoc(Strings.intern("channel_name"),Strings.create(m.channelName()));if(m.guildId()!=null)out=out.assoc(K_GUILD,Maps.of(K_ID,Strings.create(m.guildId()),K_NAME,Strings.create(m.guildName())));return out;}
	/** The message's verified channel: Discord's authenticated sender, the chat and its server, over the bot's own Gateway session. */
	Channel channel(InboundMessage m){
		AString kind=m.direct()?ChannelAuthentication.DIRECT:"GROUP".equals(m.channelType())?ChannelAuthentication.GROUP:ChannelAuthentication.CHANNEL;
		return Channel.of(DiscordAdapter.NAME,ChannelAuthentication.PROVIDER_SESSION,ChannelAuthentication.sender(m.authorId(),m.username(),m.globalName()),
				ChannelAuthentication.chat(m.channelId(),kind,m.channelName()))
			.space(m.guildId(),m.guildName(),false).message(m.id());}
	/** An agent's turn: the sender's text, or {@code {text, attachments}} when the message has attachments. */
	ACell agentMessage(InboundMessage m,String text){AVector<ACell> attachments=m.attachments();return attachments==null||attachments.isEmpty()?Strings.create(text):Maps.of(Fields.TEXT,Strings.create(text),K_ATTACHMENTS,attachments);}
	private static AMap<AString,ACell> userRecord(InboundMessage m){AMap<AString,ACell> u=Maps.of(K_ID,Strings.create(m.authorId()),K_USERNAME,Strings.create(m.username()));if(m.globalName()!=null)u=u.assoc(Strings.intern("global_name"),Strings.create(m.globalName()));return u;}

	private String sessionsRelativePath(){return managed==Managed.CONFIG
		? "config/"+spec.name()+"/sessions"
		: adapter.userStatePath(spec.userDID(adapter.engine),"sessions/"+spec.name());}
	ACell sendMessage(String channelId,AMap<AString,ACell> body){AString content=RT.ensureString(body.get(Strings.intern("content")));if(content==null||content.isBlank())throw new InvalidInputException("content is required");ACell last=null;boolean first=true;for(String chunk:MessagingText.split(content.toString(),MAX_MESSAGE_LENGTH)){AMap<AString,ACell> part=body.assoc(Strings.intern("content"),Strings.create(chunk));if(!first)part=part.dissoc(Strings.intern("message_reference"));last=call("POST","/channels/"+channelId+"/messages",part);sent.incrementAndGet();first=false;}return last;}
	private ACell send(String channel,String text,String reply){AMap<AString,ACell> body=Maps.of(Strings.intern("content"),Strings.create(text));if(reply!=null)body=body.assoc(Strings.intern("message_reference"),Maps.of(Strings.intern("message_id"),Strings.create(reply),Strings.intern("fail_if_not_exists"),CVMBool.FALSE));return sendMessage(channel,body);}
	private void sendQuietly(String channel,String text,String reply){try{send(channel,text,reply);}catch(RuntimeException e){log.debug("Discord bot '{}': notice failed: {}",spec.name(),concise(e));}}

	ACell call(String method,String route,ACell body){HttpClient client=http;String tok=token;if(client==null||tok==null)throw notRunning();return execute(client,tok,method,route,body,true);}
	private ACell execute(HttpClient client,String tok,String method,String route,ACell body,boolean retry429){
		try{HttpRequest.Builder b=HttpRequest.newBuilder(URI.create(apiUrl+route)).timeout(Duration.ofSeconds(45)).header("Authorization","Bot "+tok).header("User-Agent","DiscordBot (https://covia.ai, "+Engine.jarVersion()+")");String json=body==null?"":JSON.print(body).toString();if(body!=null)b.header("Content-Type","application/json");b.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json));adapter.requireOutboundHttp(this,method,apiUrl+route);HttpResponse<String> r=client.send(b.build(),HttpResponse.BodyHandlers.ofString());
			if(r.statusCode()==429&&retry429){long wait=1000;try{ACell parsed=JSON.parse(r.body());Object ra=JSON.json(RT.getIn(parsed,Strings.intern("retry_after")));if(ra instanceof Number n)wait=Math.min(30_000,Math.max(100,Math.round(n.doubleValue()*1000)));}catch(RuntimeException ignored){}Thread.sleep(wait);return execute(client,tok,method,route,body,false);}
			if(r.statusCode()<200||r.statusCode()>=300){failed.incrementAndGet();throw new ResponseException("Discord "+method+" "+route+" failed: HTTP "+r.statusCode(),r);}
			if(r.body()==null||r.body().isBlank())return CVMBool.TRUE;return JSON.parse(r.body());
		}catch(InterruptedException e){Thread.currentThread().interrupt();throw new JobFailedException("Discord call interrupted");}catch(java.io.IOException|IllegalArgumentException e){throw new JobFailedException("Discord "+method+" "+route+" failed: "+concise(e));}
	}
	/** Whose code it was, when a bot reports an unexpected failure in its own handling. */
	static final String OWNER=FaultException.ADAPTER.formatted(DiscordAdapter.NAME);
	/** A failure's reason, or an unexpected exception in this adapter by its type; not logged here (logFailure logs). */
	static String concise(Throwable t){String msg=FaultException.describe(OWNER,t);return msg.length()>400?msg.substring(0,400)+"…":msg;}
	/** One line for an expected failure or a fault reported elsewhere; ERROR with the stack for anything else. */
	private void logFailure(String what,InboundMessage m,Throwable t){if(CoviaException.reasonOf(t)!=null)log.warn("Discord bot '{}': {} for message {} in channel {}: {}",spec.name(),what,m.id(),m.channelId(),concise(t));else log.error("Discord bot '{}': {} for message {} in channel {}: {}",spec.name(),what,m.id(),m.channelId(),concise(t),t);}
}
