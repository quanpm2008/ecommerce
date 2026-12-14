package com.example.assistant_service.knowledge;

import com.example.assistant_service.config.AssistantProperties;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Component
public class KnowledgeLoader {

	private static final Pattern SECTION_HEADING = Pattern.compile("^##\\s+(\\d+)\\.\\s+(.+)$");

	private final List<PolicyChunk> chunks;
	private final List<Tier1Rule> tier1Rules;
	private final Map<String, List<String>> synonyms;

	public KnowledgeLoader(AssistantProperties properties, JsonMapper json) {
		String basePath = properties.knowledge().basePath();
		List<MarkdownDoc> docs = loadMarkdownDocs(basePath);
		this.chunks = parseChunks(docs);
		this.tier1Rules = loadJson(basePath, "config/tier1-faq.json", json, new TypeReference<>() {}, List.of());
		this.synonyms = loadJson(basePath, "config/synonyms.json", json, new TypeReference<>() {}, Map.of());
	}

	public List<PolicyChunk> chunks() {
		return chunks;
	}

	public List<Tier1Rule> tier1Rules() {
		return tier1Rules;
	}

	public Map<String, List<String>> synonyms() {
		return synonyms;
	}

	private static List<PolicyChunk> parseChunks(List<MarkdownDoc> docs) {
		List<PolicyChunk> all = new ArrayList<>();
		for (MarkdownDoc doc : docs) {
			List<String> lines = doc.content().lines().toList();
			int index = 0;
			Map<String, String> meta = new LinkedHashMap<>();
			if (!lines.isEmpty() && "---".equals(lines.getFirst().trim())) {
				index = 1;
				while (index < lines.size() && !"---".equals(lines.get(index).trim())) {
					String line = lines.get(index);
					int colon = line.indexOf(':');
					if (colon > 0 && !line.startsWith(" ") && !line.startsWith("-")) {
						meta.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
					}
					index++;
				}
				index++; // skip closing ---
			}

			String docId = meta.getOrDefault("id", doc.fallbackId());
			String docTitle = meta.getOrDefault("title", docId);
			String audience = meta.getOrDefault("audience", "PUBLIC").toUpperCase();
			String kind = meta.getOrDefault("kind", "canonical").toLowerCase();

			String currentSecNum = null;
			String currentSecTitle = null;
			StringBuilder body = new StringBuilder();

			for (int i = index; i < lines.size(); i++) {
				String line = lines.get(i);
				Matcher m = SECTION_HEADING.matcher(line);
				if (m.matches()) {
					flushChunk(all, docId, docTitle, audience, kind, currentSecNum, currentSecTitle, body);
					currentSecNum = m.group(1);
					currentSecTitle = m.group(2).trim();
					body.setLength(0);
				}
				else if (currentSecNum != null) {
					body.append(line).append('\n');
				}
			}
			flushChunk(all, docId, docTitle, audience, kind, currentSecNum, currentSecTitle, body);
		}
		return List.copyOf(all);
	}

	private static void flushChunk(
			List<PolicyChunk> out,
			String docId,
			String docTitle,
			String audience,
			String kind,
			String sectionNum,
			String sectionTitle,
			StringBuilder body) {
		if (sectionNum == null || sectionTitle == null) {
			return;
		}
		String trimmed = body.toString().trim();
		if (trimmed.isEmpty()) {
			return;
		}
		String policyId = docId + "#muc-" + sectionNum;
		String url = "/chinh-sach/" + docId + "#muc-" + sectionNum;
		out.add(new PolicyChunk(policyId, docId, docTitle, sectionTitle, audience, kind, url, trimmed));
	}

	private static List<MarkdownDoc> loadMarkdownDocs(String basePath) {
		List<MarkdownDoc> docs = new ArrayList<>();
		if (basePath != null && !basePath.isBlank()) {
			Path root = Path.of(basePath);
			for (String sub : List.of("policies", "faq")) {
				Path dir = root.resolve(sub);
				if (Files.isDirectory(dir)) {
					try (Stream<Path> walk = Files.list(dir)) {
						walk.filter(p -> p.getFileName().toString().endsWith(".md"))
								.filter(p -> !"README.md".equalsIgnoreCase(p.getFileName().toString()))
								.sorted()
								.forEach(p -> docs.add(readFileDoc(p)));
					}
					catch (IOException ex) {
						throw new IllegalStateException("Failed reading knowledge markdown from " + dir, ex);
					}
				}
			}
			if (!docs.isEmpty()) {
				return docs;
			}
		}

		PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
		for (String pattern : List.of("classpath*:assistant/policies/*.md", "classpath*:assistant/faq/*.md")) {
			try {
				Resource[] resources = resolver.getResources(pattern);
				Arrays.sort(resources, Comparator.comparing(r -> r.getFilename() == null ? "" : r.getFilename()));
				for (Resource r : resources) {
					if ("README.md".equalsIgnoreCase(r.getFilename())) {
						continue;
					}
					try (InputStream in = r.getInputStream()) {
						String name = r.getFilename() == null ? "doc.md" : r.getFilename();
						String fallbackId = name.replaceFirst("\\.md$", "");
						docs.add(new MarkdownDoc(fallbackId, new String(in.readAllBytes(), StandardCharsets.UTF_8)));
					}
				}
			}
			catch (IOException ex) {
				throw new IllegalStateException("Failed reading classpath knowledge resources for " + pattern, ex);
			}
		}
		return docs;
	}

	private static MarkdownDoc readFileDoc(Path path) {
		try {
			String name = path.getFileName().toString();
			return new MarkdownDoc(name.replaceFirst("\\.md$", ""), Files.readString(path, StandardCharsets.UTF_8));
		}
		catch (IOException ex) {
			throw new IllegalStateException("Failed reading " + path, ex);
		}
	}

	private static <T> T loadJson(
			String basePath, String relative, JsonMapper json, TypeReference<T> type, T fallback) {
		if (basePath != null && !basePath.isBlank()) {
			Path p = Path.of(basePath).resolve(relative);
			if (Files.isRegularFile(p)) {
				try {
					return json.readValue(Files.readString(p, StandardCharsets.UTF_8), type);
				}
				catch (IOException ex) {
					throw new IllegalStateException("Failed reading " + p, ex);
				}
			}
		}
		PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
		Resource resource = resolver.getResource("classpath:assistant/" + relative);
		if (!resource.exists()) {
			return fallback;
		}
		try (InputStream in = resource.getInputStream()) {
			return json.readValue(new String(in.readAllBytes(), StandardCharsets.UTF_8), type);
		}
		catch (IOException ex) {
			throw new IllegalStateException("Failed reading classpath resource assistant/" + relative, ex);
		}
	}

	private record MarkdownDoc(String fallbackId, String content) {}

	public record PolicyChunk(
			String policyId,
			String docId,
			String docTitle,
			String sectionTitle,
			String audience,
			String kind,
			String url,
			String body) {

		public boolean isCanonical() {
			return "canonical".equalsIgnoreCase(kind);
		}
	}

	public record Tier1Rule(
			String id,
			String audience,
			List<String> patterns,
			String policyId,
			String title,
			String answer) {

		public String url() {
			return "/chinh-sach/" + policyId;
		}
	}
}
