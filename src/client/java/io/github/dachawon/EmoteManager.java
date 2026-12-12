package io.github.dachawon;

import com.mojang.blaze3d.font.GlyphProvider;
import com.mojang.blaze3d.font.UnbakedGlyph;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.ints.IntSets;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.font.FontManager;
import net.minecraft.client.gui.font.FontOption;
import net.minecraft.client.gui.font.FontSet;
import net.minecraft.client.gui.font.GlyphStitcher;
import net.minecraft.client.gui.font.providers.BitmapProvider;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import javax.imageio.spi.IIORegistry;
import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class EmoteManager {
	private static final Logger LOGGER = LoggerFactory.getLogger("CHzK");
	private static final Pattern EMOTE_PATTERN = Pattern.compile("\\{:([a-zA-Z0-9_\\-]+):\\}");
	private static final Identifier CHZK_FONT_ID = Identifier.fromNamespaceAndPath("chzk", "emotes");
	private static final FontDescription CHZK_FONT_DESC = new FontDescription.Resource(CHZK_FONT_ID);

	private static final int EMOTE_PIXEL_HEIGHT = 32;
	private static final int MAX_EMOTE_PIXEL_WIDTH = 64;
	private static final int GLYPH_HEIGHT = 9;
	private static final int GLYPH_ASCENT = 8;
	private static final int PUA_START = 0xE000;
	private static final int PUA_END = 0xF8FF;
	private static final int MAX_CACHED_EMOTES = 1024;

	static {
		ImageIO.setUseCache(false);
		try {
			IIORegistry.getDefaultInstance().registerServiceProvider(
					new com.twelvemonkeys.imageio.plugins.webp.WebPImageReaderSpi()
			);
		} catch (Throwable t) {
			LOGGER.warn("Failed to register WebPImageReaderSpi", t);
		}
	}

	private record CachedEmote(int codepoint, String url, byte[] pngBytes) {
	}

	private final HttpClient httpClient;
	private final Map<String, CachedEmote> emoteCache = Collections.synchronizedMap(
			new LinkedHashMap<>(128, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, CachedEmote> eldest) {
					return size() > MAX_CACHED_EMOTES;
				}
			}
	);
	private final Map<String, CompletableFuture<CachedEmote>> inFlight = new ConcurrentHashMap<>();
	private int nextCodepoint = PUA_START;

	private volatile boolean fontFieldsResolved = false;
	private Field mcFontManagerField;
	private Field fontSetsField;
	private Field textureManagerField;
	private final List<Field> cachedFontProviderFields = new ArrayList<>();
	private volatile String lastDiagnosticError = null;

	private FontSet activeFontSet;
	private DynamicEmoteGlyphProvider activeProvider;

	public EmoteManager(HttpClient httpClient) {
		this.httpClient = httpClient;
	}

	public CompletableFuture<Map<String, Integer>> prepareEmotesAsync(String message, Map<String, String> emojiUrls) {
		if (message == null || message.isEmpty() || emojiUrls == null || emojiUrls.isEmpty()) {
			return CompletableFuture.completedFuture(Collections.emptyMap());
		}

		List<String> neededIds = new ArrayList<>();
		Matcher matcher = EMOTE_PATTERN.matcher(message);
		while (matcher.find()) {
			String id = matcher.group(1);
			if (emojiUrls.containsKey(id) && !neededIds.contains(id)) {
				neededIds.add(id);
			}
		}

		if (neededIds.isEmpty()) {
			return CompletableFuture.completedFuture(Collections.emptyMap());
		}

		List<CompletableFuture<CachedEmote>> futures = new ArrayList<>(neededIds.size());
		for (String id : neededIds) {
			futures.add(getOrDownloadEmote(id, emojiUrls.get(id)));
		}

		return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
				.orTimeout(3, TimeUnit.SECONDS)
				.handle((unused, err) -> {
					Map<String, Integer> ready = new ConcurrentHashMap<>();
					for (int i = 0; i < neededIds.size(); i++) {
						CompletableFuture<CachedEmote> f = futures.get(i);
						if (f.isDone() && !f.isCompletedExceptionally()) {
							CachedEmote emote = f.join();
							if (emote != null) {
								ready.put(neededIds.get(i), emote.codepoint());
							}
						}
					}
					return ready;
				});
	}

	/**
	 * Must be called on the Minecraft render/client thread before adding the chat Component.
	 * Returns null on success or a short diagnostic error string if registration failed.
	 */
	public String ensureEmotesRegisteredOnClientThread(Map<String, Integer> emoteCodepoints) {
		if (emoteCodepoints == null || emoteCodepoints.isEmpty()) return null;

		Minecraft mc = Minecraft.getInstance();
		FontManager fontManager = getFontManager(mc);
		if (fontManager == null) return reportOnce("fontManager field lookup failed");

		Map<Identifier, FontSet> fontSets = getFontSets(fontManager);
		TextureManager textureManager = getTextureManager(fontManager);
		if (fontSets == null || textureManager == null) {
			return reportOnce("fontSets=" + (fontSets != null) + ", textureManager=" + (textureManager != null));
		}

		boolean needsReload = false;
		if (activeFontSet == null || activeProvider == null || fontSets.get(CHZK_FONT_ID) != activeFontSet) {
			activeProvider = new DynamicEmoteGlyphProvider();
			activeFontSet = new FontSet(new GlyphStitcher(textureManager, CHZK_FONT_ID));
			fontSets.put(CHZK_FONT_ID, activeFontSet);
			invalidateFontProviderCaches(fontManager);

			// Re-bake any previously cached emotes after initialization or resource reload (F3+T)
			synchronized (emoteCache) {
				for (CachedEmote cached : emoteCache.values()) {
					bakeIntoProvider(activeProvider, cached);
				}
			}
			needsReload = true;
		}

		for (String id : emoteCodepoints.keySet()) {
			CachedEmote cached = emoteCache.get(id);
			if (cached != null && !activeProvider.hasGlyph(cached.codepoint())) {
				if (bakeIntoProvider(activeProvider, cached)) {
					needsReload = true;
				}
			}
		}

		if (needsReload) {
			activeFontSet.reload(
					List.of(new GlyphProvider.Conditional(activeProvider, FontOption.Filter.ALWAYS_PASS)),
					Set.of()
			);
			invalidateFontProviderCaches(fontManager);
		}
		return null;
	}

	private String reportOnce(String error) {
		if (!error.equals(lastDiagnosticError)) {
			lastDiagnosticError = error;
			LOGGER.error("[CHzK] Emote registration error: {}", error);
			return error;
		}
		return null;
	}

	public MutableComponent buildMessageWithEmotes(String text, Style baseStyle, Map<String, Integer> emoteCodepoints) {
		MutableComponent result = Component.empty();
		if (text == null || text.isEmpty()) return result;

		if (emoteCodepoints == null || emoteCodepoints.isEmpty()) {
			result.append(Component.literal(text).withStyle(baseStyle));
			return result;
		}

		Matcher matcher = EMOTE_PATTERN.matcher(text);
		int lastEnd = 0;
		while (matcher.find()) {
			if (matcher.start() > lastEnd) {
				result.append(Component.literal(text.substring(lastEnd, matcher.start())).withStyle(baseStyle));
			}

			String id = matcher.group(1);
			Integer codepoint = emoteCodepoints.get(id);
			if (codepoint != null) {
				Style emoteStyle = Style.EMPTY
						.withFont(CHZK_FONT_DESC)
						.withColor(ChatFormatting.WHITE)
						.withHoverEvent(new HoverEvent.ShowText(Component.literal(":" + id + ":")));
				result.append(Component.literal(new String(Character.toChars(codepoint))).withStyle(emoteStyle));
			} else {
				result.append(Component.literal(matcher.group(0)).withStyle(baseStyle));
			}

			lastEnd = matcher.end();
		}

		if (lastEnd < text.length()) {
			result.append(Component.literal(text.substring(lastEnd)).withStyle(baseStyle));
		}

		return result;
	}

	private CompletableFuture<CachedEmote> getOrDownloadEmote(String id, String url) {
		CachedEmote existing = emoteCache.get(id);
		if (existing != null && existing.url().equals(url)) {
			return CompletableFuture.completedFuture(existing);
		}

		return inFlight.computeIfAbsent(id, key -> {
			HttpRequest request = HttpRequest.newBuilder()
					.uri(URI.create(url))
					.timeout(Duration.ofSeconds(5))
					.GET()
					.header("User-Agent", "Mozilla/5.0")
					.build();

			return httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray())
					.thenApply(response -> {
						if (response.statusCode() != 200) {
							LOGGER.warn("[CHzK] Failed to download emote {} (HTTP {})", id, response.statusCode());
							return null;
						}
						byte[] pngBytes = normalizeToPng(id, response.body());
						if (pngBytes == null) return null;

						synchronized (emoteCache) {
							CachedEmote already = emoteCache.get(id);
							int cp = (already != null) ? already.codepoint() : allocateCodepoint();
							if (cp == -1) return null;
							CachedEmote created = new CachedEmote(cp, url, pngBytes);
							emoteCache.put(id, created);
							return created;
						}
					})
					.exceptionally(e -> {
						LOGGER.warn("[CHzK] Error downloading emote {}", id, e);
						return null;
					})
					.whenComplete((res, err) -> inFlight.remove(key));
		});
	}

	private int allocateCodepoint() {
		if (nextCodepoint > PUA_END) {
			nextCodepoint = PUA_START;
		}
		return nextCodepoint++;
	}

	private byte[] normalizeToPng(String id, byte[] rawBytes) {
		if (rawBytes == null || rawBytes.length == 0) return null;
		try {
			BufferedImage src = ImageIO.read(new ByteArrayInputStream(rawBytes));
			if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) {
				LOGGER.warn("[CHzK] Could not decode emote {} ({} bytes)", id, rawBytes.length);
				return null;
			}

			int targetW = Math.clamp(Math.round((double) EMOTE_PIXEL_HEIGHT * src.getWidth() / src.getHeight()), 1, MAX_EMOTE_PIXEL_WIDTH);
			BufferedImage scaled = new BufferedImage(targetW, EMOTE_PIXEL_HEIGHT, BufferedImage.TYPE_INT_ARGB);
			Graphics2D g = scaled.createGraphics();
			try {
				g.setComposite(AlphaComposite.Src);
				g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
				g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
				g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
				g.drawImage(src, 0, 0, targetW, EMOTE_PIXEL_HEIGHT, null);
			} finally {
				g.dispose();
			}

			ByteArrayOutputStream baos = new ByteArrayOutputStream();
			ImageIO.write(scaled, "png", baos);
			return baos.toByteArray();
		} catch (IOException e) {
			LOGGER.warn("[CHzK] Failed to convert emote {} to PNG", id, e);
			return null;
		}
	}

	private boolean bakeIntoProvider(DynamicEmoteGlyphProvider target, CachedEmote emote) {
		try {
			Identifier texId = Identifier.fromNamespaceAndPath("chzk", "emote_" + Integer.toHexString(emote.codepoint()));
			BitmapProvider.Definition definition = new BitmapProvider.Definition(
					texId,
					GLYPH_HEIGHT,
					GLYPH_ASCENT,
					new int[][]{{emote.codepoint()}}
			);
			ResourceManager rm = createSingleImageResourceManager(emote.pngBytes());
			GlyphProvider loaded = definition.unpack().left().orElseThrow().load(rm);
			UnbakedGlyph glyph = loaded.getGlyph(emote.codepoint());
			if (glyph != null) {
				target.putGlyph(emote.codepoint(), glyph, loaded);
				return true;
			}
			loaded.close();
			LOGGER.warn("[CHzK] BitmapProvider returned null glyph for codepoint {}", Integer.toHexString(emote.codepoint()));
		} catch (Exception e) {
			LOGGER.error("[CHzK] Failed to bake emote glyph {}", Integer.toHexString(emote.codepoint()), e);
		}
		return false;
	}

	private ResourceManager createSingleImageResourceManager(byte[] pngBytes) {
		return (ResourceManager) Proxy.newProxyInstance(
				ResourceManager.class.getClassLoader(),
				new Class<?>[]{ResourceManager.class},
				(proxy, method, args) -> switch (method.getName()) {
					case "open" -> new ByteArrayInputStream(pngBytes);
					case "toString" -> "CHzKEmoteResourceManager";
					case "hashCode" -> System.identityHashCode(proxy);
					case "equals" -> args != null && args.length == 1 && proxy == args[0];
					default -> throw new UnsupportedOperationException("Unsupported ResourceManager method: " + method.getName());
				}
		);
	}

	private void resolveFontFields(FontManager sampleFontManager) {
		if (fontFieldsResolved) return;
		synchronized (this) {
			if (fontFieldsResolved) return;
			try {
				mcFontManagerField = findField(Minecraft.class, "fontManager", FontManager.class);
				textureManagerField = findField(FontManager.class, "textureManager", TextureManager.class);
				fontSetsField = findFontSetsField(sampleFontManager);

				for (Field f : FontManager.class.getDeclaredFields()) {
					if (Font.Provider.class.isAssignableFrom(f.getType())) {
						f.setAccessible(true);
						cachedFontProviderFields.add(f);
					}
				}
			} catch (ReflectiveOperationException e) {
				LOGGER.error("[CHzK] Failed to resolve FontManager fields", e);
			}
			fontFieldsResolved = true;
		}
	}

	private Field findField(Class<?> owner, String preferredName, Class<?> expectedType) {
		try {
			Field direct = owner.getDeclaredField(preferredName);
			if (expectedType.isAssignableFrom(direct.getType())) {
				direct.setAccessible(true);
				return direct;
			}
		} catch (NoSuchFieldException ignored) {
		}
		for (Field f : owner.getDeclaredFields()) {
			if (expectedType.isAssignableFrom(f.getType())) {
				f.setAccessible(true);
				return f;
			}
		}
		return null;
	}

	private Field findFontSetsField(FontManager fontManager) throws IllegalAccessException {
		try {
			Field direct = FontManager.class.getDeclaredField("fontSets");
			if (Map.class.isAssignableFrom(direct.getType())) {
				direct.setAccessible(true);
				return direct;
			}
		} catch (NoSuchFieldException ignored) {
		}
		if (fontManager != null) {
			for (Field f : FontManager.class.getDeclaredFields()) {
				if (Map.class.isAssignableFrom(f.getType())) {
					f.setAccessible(true);
					Object val = f.get(fontManager);
					if (val instanceof Map<?, ?> map && map.containsKey(Minecraft.DEFAULT_FONT)) {
						return f;
					}
				}
			}
		}
		return null;
	}

	private void invalidateFontProviderCaches(FontManager fontManager) {
		for (Field f : cachedFontProviderFields) {
			try {
				Object provider = f.get(fontManager);
				if (provider != null) {
					Method invalidate = provider.getClass().getMethod("invalidate");
					invalidate.setAccessible(true);
					invalidate.invoke(provider);
				}
			} catch (ReflectiveOperationException ignored) {
			}
		}
	}

	private FontManager getFontManager(Minecraft mc) {
		if (mcFontManagerField == null) {
			resolveFontFields(null);
		}
		if (mcFontManagerField == null) return null;
		try {
			FontManager fm = (FontManager) mcFontManagerField.get(mc);
			if (fm != null && (fontSetsField == null || textureManagerField == null)) {
				fontFieldsResolved = false;
				resolveFontFields(fm);
			}
			return fm;
		} catch (IllegalAccessException e) {
			LOGGER.error("[CHzK] Failed to access Minecraft.fontManager", e);
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private Map<Identifier, FontSet> getFontSets(FontManager fontManager) {
		if (fontSetsField == null) {
			fontFieldsResolved = false;
			resolveFontFields(fontManager);
		}
		if (fontSetsField == null) return null;
		try {
			return (Map<Identifier, FontSet>) fontSetsField.get(fontManager);
		} catch (IllegalAccessException e) {
			LOGGER.error("[CHzK] Failed to access FontManager.fontSets", e);
			return null;
		}
	}

	private TextureManager getTextureManager(FontManager fontManager) {
		if (textureManagerField == null) return null;
		try {
			return (TextureManager) textureManagerField.get(fontManager);
		} catch (IllegalAccessException e) {
			LOGGER.error("[CHzK] Failed to access FontManager.textureManager", e);
			return null;
		}
	}

	private static final class DynamicEmoteGlyphProvider implements GlyphProvider {
		private final Map<Integer, UnbakedGlyph> glyphs = new ConcurrentHashMap<>();
		private final List<GlyphProvider> backingProviders = Collections.synchronizedList(new ArrayList<>());

		void putGlyph(int codepoint, UnbakedGlyph glyph, GlyphProvider backingProvider) {
			glyphs.put(codepoint, glyph);
			backingProviders.add(backingProvider);
		}

		boolean hasGlyph(int codepoint) {
			return glyphs.containsKey(codepoint);
		}

		@Override
		public UnbakedGlyph getGlyph(int codepoint) {
			return glyphs.get(codepoint);
		}

		@Override
		public IntSet getSupportedGlyphs() {
			return IntSets.unmodifiable(new IntOpenHashSet(glyphs.keySet()));
		}

		@Override
		public void close() {
			synchronized (backingProviders) {
				for (GlyphProvider provider : backingProviders) {
					try {
						provider.close();
					} catch (Exception ignored) {
					}
				}
				backingProviders.clear();
			}
			glyphs.clear();
		}
	}
}
