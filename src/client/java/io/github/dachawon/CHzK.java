package io.github.dachawon;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.components.ChatComponent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Function;

public class CHzK implements ClientModInitializer {
	private static final int CMD_PING = 0;
	private static final int CMD_AUTH = 100;
	private static final int CMD_PONG = 10000;
	private static final int CMD_AUTH_SUCCESS = 10100;
	private static final int CMD_CHAT = 93101;
	private static final int CMD_DONATION = 93102;
	private static final int MSG_TYPE_CHAT = 1;
	private static final int MSG_TYPE_DONATION = 10;

	private static volatile boolean chatAccessorResolved = false;
	private static Field guiHudField;
	private static Method chatGetterMethod;

	private final HttpClient httpClient = HttpClient.newBuilder()
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build();
	private final EmoteManager emoteManager = new EmoteManager(httpClient);
	private final Gson gson = new Gson();
	private final Object dispatchLock = new Object();

	private CompletableFuture<Void> chatDispatchTail = CompletableFuture.completedFuture(null);
	private WebSocket webSocket;
	private String broadcasterId = "";
	private volatile boolean isEnabled = false;

	private Path getConfigPath() {
		return Minecraft.getInstance().gameDirectory.toPath().resolve("chzk_config.txt");
	}

	private void saveChannelId(String id) {
		try {
			Files.writeString(getConfigPath(), id);
		} catch (IOException ignored) {
		}
	}

	private String loadChannelId() {
		try {
			Path path = getConfigPath();
			if (Files.exists(path)) {
				return Files.readString(path).strip();
			}
		} catch (IOException ignored) {
		}
		return "";
	}

	private String sanitize(String input) {
		return input == null ? "" : input.replace("§", "");
	}

	private void disconnectIfConnected() {
		isEnabled = false;
		if (webSocket != null) {
			webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "");
			webSocket = null;
		}
	}

	@Override
	public void onInitializeClient() {
		String saved = loadChannelId();
		if (!saved.isEmpty()) {
			this.broadcasterId = saved;
		}
		registerCommands();
	}

	private void registerCommands() {
		ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
			dispatcher.register(ClientCommands.literal("chzk")
					.then(ClientCommands.literal("set").then(ClientCommands.argument("id", StringArgumentType.word()).executes(ctx -> {
						this.broadcasterId = StringArgumentType.getString(ctx, "id");
						saveChannelId(this.broadcasterId);
						ctx.getSource().sendFeedback(Component.literal("§a[CHzK] 채널 ID 저장 완료: " + broadcasterId));
						return 1;
					})))
					.then(ClientCommands.literal("on").executes(ctx -> {
						if (this.broadcasterId.isEmpty()) {
							ctx.getSource().sendFeedback(Component.literal("§c[CHzK] 먼저 /chzk set <id> 로 채널 ID를 설정하세요."));
							return 0;
						}
						disconnectIfConnected();
						isEnabled = true;
						ctx.getSource().sendFeedback(Component.literal("§e[CHzK] 연결 중..."));
						connect();
						return 1;
					}))
					.then(ClientCommands.literal("off").executes(ctx -> {
						disconnectIfConnected();
						ctx.getSource().sendFeedback(Component.literal("§c[CHzK] 연결을 종료했습니다."));
						return 1;
					}))
			);
		});
	}

	private void connect() {
		String liveStatusUrl = "https://api.chzzk.naver.com/polling/v2/channels/" + this.broadcasterId + "/live-status";

		HttpRequest statusRequest = HttpRequest.newBuilder()
				.uri(URI.create(liveStatusUrl))
				.GET()
				.header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
				.build();

		httpClient.sendAsync(statusRequest, HttpResponse.BodyHandlers.ofString())
				.thenAccept(statusResponse -> {
					if (statusResponse.statusCode() == 200) {
						try {
							JsonObject json = gson.fromJson(statusResponse.body(), JsonObject.class);
							JsonObject content = json.getAsJsonObject("content");

							if ("CLOSE".equals(content.get("status").getAsString())) {
								sendMessageToGame("§c[CHzK] 스트리머가 오프라인 상태입니다.");
								return;
							}

							String chatChannelId = content.get("chatChannelId").getAsString();
							fetchAccessToken(chatChannelId);

						} catch (Exception e) {
							sendMessageToGame("§c[CHzK] 방송 정보를 불러오지 못했습니다.");
						}
					}
				}).exceptionally(e -> {
					sendMessageToGame("§c[CHzK] 서버 연결에 실패했습니다.");
					return null;
				});
	}

	private void fetchAccessToken(String chatChannelId) {
		String encodedId = URLEncoder.encode(chatChannelId, StandardCharsets.UTF_8);
		String tokenUrl = "https://comm-api.game.naver.com/nng_main/v1/chats/access-token?channelId=" + encodedId + "&chatType=STREAMING";

		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create(tokenUrl))
				.GET()
				.header("User-Agent", "Mozilla/5.0")
				.build();

		httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
				.thenAccept(response -> {
					if (response.statusCode() == 200) {
						try {
							JsonObject json = gson.fromJson(response.body(), JsonObject.class);
							String accessToken = json.getAsJsonObject("content").get("accessToken").getAsString();
							connectWebSocket(accessToken, chatChannelId);
						} catch (Exception e) {
							sendMessageToGame("§c[CHzK] 토큰 발급에 실패했습니다.");
						}
					}
				}).exceptionally(e -> {
					sendMessageToGame("§c[CHzK] 토큰 서버 연결에 실패했습니다.");
					return null;
				});
	}

	private void connectWebSocket(String accessToken, String chatChannelId) {
		sendMessageToGame("§e[CHzK] 채팅 서버에 연결 중...");

		httpClient.newWebSocketBuilder().buildAsync(URI.create("wss://kr-ss1.chat.naver.com/chat"), new WebSocket.Listener() {
			private final StringBuffer messageBuffer = new StringBuffer();

			@Override
			public void onOpen(WebSocket webSocket) {
				CHzK.this.webSocket = webSocket;

				JsonObject authBdy = new JsonObject();
				authBdy.addProperty("uid", "");
				authBdy.addProperty("devType", 2001);
				authBdy.addProperty("accTkn", accessToken);
				authBdy.addProperty("auth", "READ");

				JsonObject authPacket = new JsonObject();
				authPacket.addProperty("ver", "2");
				authPacket.addProperty("cmd", CMD_AUTH);
				authPacket.addProperty("svcid", "game");
				authPacket.addProperty("cid", chatChannelId);
				authPacket.addProperty("tid", System.currentTimeMillis());
				authPacket.add("bdy", authBdy);

				webSocket.sendText(gson.toJson(authPacket), true);
				startHeartbeat(webSocket);
				WebSocket.Listener.super.onOpen(webSocket);
			}

			@Override
			public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
				if (!isEnabled) return null;

				messageBuffer.append(data);
				if (!last) return WebSocket.Listener.super.onText(webSocket, data, last);

				String fullMessage = messageBuffer.toString();
				messageBuffer.setLength(0);

				try {
					JsonObject json = gson.fromJson(fullMessage, JsonObject.class);
					int cmd = getInt(json, "cmd", -1);

					if (cmd == CMD_PING) {
						JsonObject pong = new JsonObject();
						pong.addProperty("ver", "2");
						pong.addProperty("cmd", CMD_PONG);
						webSocket.sendText(gson.toJson(pong), true);
					} else if (cmd == CMD_AUTH_SUCCESS) {
						sendMessageToGame("§a[CHzK] 채팅 연결 완료!");
					} else if (cmd == CMD_CHAT || cmd == CMD_DONATION) {
						if (json.has("bdy") && json.get("bdy").isJsonArray()) {
							handleChatBatch(json.getAsJsonArray("bdy"), cmd == CMD_DONATION);
						}
					}
				} catch (Exception ignored) {
				}

				return WebSocket.Listener.super.onText(webSocket, data, last);
			}

			@Override
			public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
				sendMessageToGame("§c[CHzK] 연결이 끊어졌습니다. (코드: " + statusCode + ")");
				return WebSocket.Listener.super.onClose(webSocket, statusCode, reason);
			}

			@Override
			public void onError(WebSocket webSocket, Throwable error) {
				sendMessageToGame("§c[CHzK] 웹소켓 오류가 발생했습니다.");
				WebSocket.Listener.super.onError(webSocket, error);
			}
		}).thenAccept(ws -> CHzK.this.webSocket = ws);
	}

	private void handleChatBatch(JsonArray body, boolean isDonationPacket) {
		for (JsonElement element : body) {
			if (!element.isJsonObject()) continue;
			try {
				JsonObject chat = element.getAsJsonObject();
				int msgTypeCode = getInt(chat, "msgTypeCode", -1);

				if (isDonationPacket || msgTypeCode == MSG_TYPE_DONATION) {
					handleDonationMessage(chat);
				} else if (msgTypeCode == MSG_TYPE_CHAT) {
					handleNormalChat(chat);
				}
			} catch (Exception ignored) {
			}
		}
	}

	private void handleNormalChat(JsonObject chat) {
		JsonObject profile = parseEmbeddedJson(chat, "profile");
		if (profile == null) return;

		String nickname = sanitize(getString(profile, "nickname", "익명"));
		if (nickname.isEmpty()) nickname = "익명";

		String msg = sanitize(getString(chat, "msg", ""));
		if (msg.isEmpty()) return;

		JsonObject extras = parseEmbeddedJson(chat, "extras");
		Map<String, String> emojiUrls = extractEmojiUrls(extras);
		final String finalNickname = nickname;

		enqueueChatWithEmotes(msg, emojiUrls, emoteCodepoints -> {
			MutableComponent component = Component.literal("<" + finalNickname + "> ")
					.withStyle(ChatFormatting.GRAY);
			component.append(emoteManager.buildMessageWithEmotes(
					msg,
					Style.EMPTY.withColor(ChatFormatting.WHITE),
					emoteCodepoints
			));
			return component;
		});
	}

	private void handleDonationMessage(JsonObject chat) {
		JsonObject extras = parseEmbeddedJson(chat, "extras");
		String nickname = resolveDonationNickname(chat, extras);
		long payAmount = getLong(extras, "payAmount", 0L);
		String donationLabel = formatDonationLabel(getString(extras, "donationType", "CHAT"));
		String msg = sanitize(getString(chat, "msg", "")).strip();
		Map<String, String> emojiUrls = extractEmojiUrls(extras);

		enqueueChatWithEmotes(msg, emojiUrls, emoteCodepoints -> {
			MutableComponent component = Component.literal("[" + donationLabel + "] ")
					.withStyle(ChatFormatting.GOLD)
					.append(Component.literal(nickname).withStyle(ChatFormatting.YELLOW));
			if (payAmount > 0) {
				component.append(Component.literal(" (" + String.format(Locale.KOREA, "%,d치즈", payAmount) + ")")
						.withStyle(ChatFormatting.GOLD));
			}
			if (!msg.isEmpty()) {
				component.append(Component.literal(" "));
				component.append(emoteManager.buildMessageWithEmotes(
						msg,
						Style.EMPTY.withColor(ChatFormatting.WHITE),
						emoteCodepoints
				));
			}
			return component;
		});
	}

	private void enqueueChatWithEmotes(
			String msg,
			Map<String, String> emojiUrls,
			Function<Map<String, Integer>, Component> componentBuilder
	) {
		CompletableFuture<Map<String, Integer>> emotesFuture = emoteManager.prepareEmotesAsync(msg, emojiUrls);
		synchronized (dispatchLock) {
			chatDispatchTail = chatDispatchTail.thenCombine(emotesFuture, (ignored, emoteCodepoints) -> {
				if (isEnabled) {
					sendComponentToGame(emoteCodepoints, componentBuilder);
				}
				return (Void) null;
			}).exceptionally(e -> (Void) null);
		}
	}

	private Map<String, String> extractEmojiUrls(JsonObject extras) {
		if (extras == null || !extras.has("emojis") || !extras.get("emojis").isJsonObject()) {
			return Collections.emptyMap();
		}
		JsonObject emojisObj = extras.getAsJsonObject("emojis");
		Map<String, String> result = new HashMap<>(emojisObj.size());
		for (Map.Entry<String, JsonElement> entry : emojisObj.entrySet()) {
			if (entry.getValue() != null && entry.getValue().isJsonPrimitive()) {
				String url = entry.getValue().getAsString();
				if (url != null && !url.isEmpty()) {
					result.put(entry.getKey(), url);
				}
			}
		}
		return result;
	}

	private String resolveDonationNickname(JsonObject chat, JsonObject extras) {
		if (extras != null && extras.has("isAnonymous") && !extras.get("isAnonymous").isJsonNull()
				&& extras.get("isAnonymous").getAsBoolean()) {
			return "익명";
		}

		JsonObject profile = parseEmbeddedJson(chat, "profile");
		String nickname = sanitize(getString(profile, "nickname", ""));
		if (!nickname.isEmpty()) return nickname;

		String extraNickname = sanitize(getString(extras, "nickname", ""));
		return extraNickname.isEmpty() ? "익명" : extraNickname;
	}

	private String formatDonationLabel(String donationType) {
		return switch (donationType) {
			case "VIDEO" -> "영상후원";
			case "MISSION", "MISSION_PARTICIPATION" -> "미션후원";
			default -> "후원";
		};
	}

	private JsonObject parseEmbeddedJson(JsonObject parent, String key) {
		if (parent == null || !parent.has(key) || parent.get(key).isJsonNull()) return null;
		JsonElement element = parent.get(key);
		if (element.isJsonObject()) return element.getAsJsonObject();
		if (element.isJsonPrimitive()) {
			String raw = element.getAsString();
			if (raw != null && !raw.isEmpty()) {
				return gson.fromJson(raw, JsonObject.class);
			}
		}
		return null;
	}

	private int getInt(JsonObject obj, String key, int defaultValue) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return defaultValue;
		return obj.get(key).getAsInt();
	}

	private long getLong(JsonObject obj, String key, long defaultValue) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return defaultValue;
		return obj.get(key).getAsLong();
	}

	private String getString(JsonObject obj, String key, String defaultValue) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) return defaultValue;
		return obj.get(key).getAsString();
	}

	private void startHeartbeat(WebSocket webSocket) {
		Thread heartbeatThread = new Thread(() -> {
			try {
				while (isEnabled && !webSocket.isInputClosed()) {
					Thread.sleep(20000);
					if (isEnabled && !webSocket.isInputClosed()) {
						JsonObject ping = new JsonObject();
						ping.addProperty("ver", "2");
						ping.addProperty("cmd", CMD_PING);
						webSocket.sendText(gson.toJson(ping), true);
					}
				}
			} catch (InterruptedException ignored) {
			}
		});
		heartbeatThread.setDaemon(true);
		heartbeatThread.start();
	}

	private static void resolveChatAccessor() {
		if (chatAccessorResolved) return;
		synchronized (CHzK.class) {
			if (chatAccessorResolved) return;
			try {
				// Minecraft >= 26.2: gui.hud.getChat()
				Field hudField = Gui.class.getField("hud");
				Method getChat = hudField.getType().getMethod("getChat");
				guiHudField = hudField;
				chatGetterMethod = getChat;
			} catch (NoSuchFieldException | NoSuchMethodException e) {
				try {
					// Minecraft 26.1: gui.getChat()
					chatGetterMethod = Gui.class.getMethod("getChat");
				} catch (NoSuchMethodException ignored) {
				}
			}
			chatAccessorResolved = true;
		}
	}

	private static ChatComponent getChatComponent(Minecraft mc) {
		if (mc.gui == null) return null;
		resolveChatAccessor();
		try {
			if (guiHudField != null && chatGetterMethod != null) {
				Object hud = guiHudField.get(mc.gui);
				return hud != null ? (ChatComponent) chatGetterMethod.invoke(hud) : null;
			}
			if (chatGetterMethod != null) {
				return (ChatComponent) chatGetterMethod.invoke(mc.gui);
			}
		} catch (ReflectiveOperationException ignored) {
		}
		return null;
	}

	private void sendComponentToGame(
			Map<String, Integer> emoteCodepoints,
			Function<Map<String, Integer>, Component> componentBuilder
	) {
		Minecraft mc = Minecraft.getInstance();
		if (getChatComponent(mc) != null) {
			mc.execute(() -> {
				ChatComponent chat = getChatComponent(mc);
				if (chat != null) {
					String err = emoteManager.ensureEmotesRegisteredOnClientThread(emoteCodepoints);
					if (err != null) {
						chat.addClientSystemMessage(Component.literal("§c[CHzK] 이모티콘 등록 실패: " + err));
					}
					chat.addClientSystemMessage(componentBuilder.apply(emoteCodepoints));
				}
			});
		}
	}

	private void sendMessageToGame(String message) {
		Minecraft mc = Minecraft.getInstance();
		if (getChatComponent(mc) != null) {
			mc.execute(() -> {
				ChatComponent chat = getChatComponent(mc);
				if (chat != null) {
					chat.addClientSystemMessage(Component.literal(message));
				}
			});
		}
	}
}
