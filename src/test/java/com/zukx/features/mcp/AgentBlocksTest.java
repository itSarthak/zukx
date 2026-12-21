package com.zukx.features.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

/** How a tool's flat arguments become a block, and what they may not do to one. */
class AgentBlocksTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ASSET = "6f1c2a4e-9d2b-4f0a-8c36-1b2a3c4d5e6f";

  private static ObjectNode json(String block) {
    try {
      return (ObjectNode) JSON.readTree(block.replace('\'', '"'));
    } catch (JsonProcessingException invalid) {
      throw new AssertionError(invalid);
    }
  }

  private static AgentBlocks.Fields fields(Object... pairs) {
    var values = new HashMap<String, Object>();
    for (int i = 0; i < pairs.length; i += 2) {
      values.put((String) pairs[i], pairs[i + 1]);
    }
    return JSON.convertValue(values, AgentBlocks.Fields.class);
  }

  private static ObjectNode create(BlockType type, Object... pairs) {
    return AgentBlocks.create(type, "b", fields(pairs));
  }

  private static ObjectNode update(String block, Object... pairs) {
    return AgentBlocks.update(json(block), null, fields(pairs));
  }

  private static void refused(String hint, Runnable change) {
    var refusal = assertThrows(McpToolFailure.class, change::run);
    assertTrue(refusal.getMessage().contains(hint), refusal.getMessage());
  }

  @Test
  void startsEveryBlockTheWayTheEditorDoes() {
    assertEquals(json("{'id':'b','type':'text','text':''}"), create(BlockType.TEXT));
    assertEquals(json("{'id':'b','type':'code','text':''}"), create(BlockType.CODE));
    assertEquals(json("{'id':'b','type':'divider'}"), create(BlockType.DIVIDER));
    assertEquals(
        json("{'id':'b','type':'image','alt':'','decorative':false}"), create(BlockType.IMAGE));
    assertEquals(json("{'id':'b','type':'url-embed','url':''}"), create(BlockType.URL_EMBED));
    assertEquals(
        json("{'id':'b','type':'html-embed','html':'','scripts':false,'height':250}"),
        create(BlockType.HTML_EMBED));
    assertEquals(
        json("{'id':'b','type':'table','rows':[['','',''],['','',''],['','','']]}"),
        create(BlockType.TABLE));
  }

  @Test
  void namesTheSeventeenTypesTheEditorHas() {
    assertEquals(
        List.of(
            "text",
            "heading",
            "subheading",
            "subtitle",
            "kicker",
            "block-quote",
            "pull-quote",
            "bulleted-list",
            "numbered-list",
            "code",
            "private-note",
            "tk-reminder",
            "table",
            "divider",
            "image",
            "html-embed",
            "url-embed"),
        List.of(BlockType.values()).stream().map(BlockType::value).toList());
  }

  @Test
  void buildsBlocksFromTheirFields() {
    assertEquals(
        json(
            "{'id':'b','type':'text','text':'A lead','richText':'A <strong>lead</strong>',"
                + "'alignment':'center','dropCap':true}"),
        create(BlockType.TEXT, "markdown", "A **lead**", "alignment", "center", "dropCap", true));
    assertEquals(
        json("{'id':'b','type':'code','text':'**a** <u>\\n  b'}"),
        create(BlockType.CODE, "markdown", "**a** <u>\r\n  b"));
    assertEquals(
        json("{'id':'b','type':'url-embed','url':'https://a.io/v'}"),
        create(BlockType.URL_EMBED, "url", " https://a.io/v "));
    assertEquals(
        json("{'id':'b','type':'table','rows':[['a'],['1']]}"),
        create(BlockType.TABLE, "tableMarkdown", "| a |\n|---|\n| 1 |"));
    assertEquals(
        json("{'id':'b','type':'image','assetId':'" + ASSET + "','alt':'Cat','decorative':false}"),
        create(BlockType.IMAGE, "assetId", ASSET.toUpperCase(), "alt", "Cat"));
    assertEquals(
        json("{'id':'b','type':'image','assetId':'" + ASSET + "','alt':'','decorative':true}"),
        create(BlockType.IMAGE, "assetId", ASSET, "decorative", true));
  }

  @ParameterizedTest
  @EnumSource(BlockType.class)
  void refusesFieldsThatAreNotPartOfTheType(BlockType type) {
    Map<String, Object> every =
        Map.of(
            "markdown", "x",
            "alignment", "left",
            "dropCap", true,
            "url", "https://a.io",
            "html", "<p></p>",
            "height", 100,
            "assetId", ASSET,
            "alt", "x",
            "decorative", true,
            "tableMarkdown", "|a|\n|-|");
    every.forEach(
        (name, value) -> {
          boolean allowed =
              switch (type) {
                case TABLE -> name.equals("tableMarkdown");
                case DIVIDER -> false;
                case IMAGE -> List.of("assetId", "alt", "decorative").contains(name);
                case URL_EMBED -> name.equals("url");
                case HTML_EMBED -> name.equals("html") || name.equals("height");
                case TEXT -> List.of("markdown", "alignment", "dropCap").contains(name);
                default -> name.equals("markdown") || name.equals("alignment");
              };
          if (!allowed) {
            refused("does not apply", () -> create(type, name, value));
          }
        });
  }

  @Test
  void changesOnlyTheGivenFields() {
    String stored =
        "{'id':'b','type':'text','text':'old','alignment':'right','dropCap':true,"
            + "'richText':'<em>old</em>'}";
    assertEquals(
        json("{'id':'b','type':'text','text':'new','alignment':'right','dropCap':true}"),
        update(stored, "markdown", "new"));
    assertEquals(
        json(
            "{'id':'b','type':'text','text':'old','alignment':'left','dropCap':true,"
                + "'richText':'<em>old</em>'}"),
        update(stored, "alignment", "left"));
  }

  @Test
  void keepsTheStoredMarkupWhenTheMarkdownComesBackUnchanged() {
    // An older spelling of bold that writing the Markdown afresh would normalise.
    String stored = "{'id':'b','type':'heading','text':'a b','richText':'a <b>b</b>'}";
    assertEquals(json(stored), update(stored, "markdown", "a **b**"));
    String code = "{'id':'b','type':'code','text':'x'}";
    assertEquals(json(code), update(code, "markdown", "x"));
  }

  @Test
  void convertsBetweenTextTypesAsTheEditorDoes() {
    String stored =
        "{'id':'b','type':'text','text':'a','alignment':'center','dropCap':true,"
            + "'richText':'<u>a</u>'}";
    assertEquals(
        json("{'id':'b','type':'kicker','text':'a','alignment':'center','richText':'<u>a</u>'}"),
        AgentBlocks.update(json(stored), BlockType.KICKER, fields()));
    assertEquals(
        json("{'id':'b','type':'code','text':'let a'}"),
        AgentBlocks.update(
            json("{'id':'b','type':'text','text':'a','richText':'<u>a</u>'}"),
            BlockType.CODE,
            fields("markdown", "let a")));
    refused("convert", () -> AgentBlocks.update(json(stored), BlockType.TABLE, fields()));
    refused(
        "convert",
        () -> AgentBlocks.update(json("{'id':'b','type':'divider'}"), BlockType.TEXT, fields()));
    refused(
        "does not apply",
        () -> AgentBlocks.update(json(stored), BlockType.HEADING, fields("dropCap", true)));
  }

  @Test
  void neverSwitchesScriptsOn() {
    String scripted =
        "{'id':'b','type':'html-embed','html':'<p>a</p>','scripts':true,'height':300}";
    assertEquals(false, create(BlockType.HTML_EMBED, "html", "<p></p>").get("scripts").asBoolean());
    assertEquals(
        json("{'id':'b','type':'html-embed','html':'<p>b</p>','scripts':false,'height':300}"),
        update(scripted, "html", "<p>b</p>"));
    // Nothing about the code changes, so the author's choice stays.
    assertEquals(
        json("{'id':'b','type':'html-embed','html':'<p>a</p>','scripts':true,'height':500}"),
        update(scripted, "height", 500));
    assertEquals(json(scripted), update(scripted, "html", "<p>a</p>"));
  }

  @Test
  void checksImagesUrlsAndSizes() {
    refused("alt", () -> create(BlockType.IMAGE, "assetId", ASSET));
    refused(
        "alt",
        () ->
            update("{'id':'b','type':'image','assetId':'" + ASSET + "','alt':'Cat'}", "alt", " "));
    refused("asset_id", () -> create(BlockType.IMAGE, "assetId", "nope", "alt", "x"));
    refused("alt", () -> create(BlockType.IMAGE, "alt", "x".repeat(1_001)));
    for (String url : new String[] {"ftp://a.io", "a.io", "https://a b.io", "https://u@a.io"}) {
      refused("url", () -> create(BlockType.URL_EMBED, "url", url));
    }
    refused("url", () -> create(BlockType.URL_EMBED, "url", "https://a.io/" + "a".repeat(2_048)));
    refused("height", () -> create(BlockType.HTML_EMBED, "height", 79));
    refused("height", () -> create(BlockType.HTML_EMBED, "height", 1_201));
    refused("html", () -> create(BlockType.HTML_EMBED, "html", "a".repeat(100_001)));
    refused("table_markdown", () -> create(BlockType.TABLE, "tableMarkdown", "not a table"));
    refused("50000", () -> create(BlockType.CODE, "markdown", "a".repeat(50_001)));
    refused("NUL", () -> create(BlockType.CODE, "markdown", "a\u0000"));
    assertEquals(
        json("{'id':'b','type':'image','alt':'Cat'}"),
        update("{'id':'b','type':'image','assetId':'" + ASSET + "','alt':'Cat'}", "assetId", ""));
  }

  @Test
  void saysWhenMarkdownForOneBlockStartsAnother() {
    refused("insert_blocks", () -> create(BlockType.TEXT, "markdown", "## Title"));
    refused("insert_blocks", () -> create(BlockType.PRIVATE_NOTE, "markdown", "a\n```\nb\n```"));
    refused("insert_blocks", () -> create(BlockType.HEADING, "markdown", "# Title"));
    refused("without", () -> create(BlockType.BULLETED_LIST, "markdown", "- item"));
    refused("without", () -> create(BlockType.NUMBERED_LIST, "markdown", "1. item"));
    refused("without", () -> create(BlockType.PULL_QUOTE, "markdown", "> said"));
    assertEquals("- yes", create(BlockType.PRIVATE_NOTE, "markdown", "- yes").get("text").asText());
  }

  static List<String> editorBlocks() {
    return List.of(
        "{'id':'b','type':'text','text':'a b','richText':'a <strong>b</strong>','dropCap':true}",
        "{'id':'b','type':'heading','text':'# x & <y>'}",
        "{'id':'b','type':'subheading','text':'two\\nlines','alignment':'right'}",
        "{'id':'b','type':'subtitle','text':'s','richText':'<em>s</em>','alignment':'center'}",
        "{'id':'b','type':'kicker','text':'k','richText':'<u>k</u>'}",
        "{'id':'b','type':'block-quote','text':'> q','richText':'<s>&gt; q</s>'}",
        "{'id':'b','type':'pull-quote','text':'p','richText':'<small>p</small>'}",
        "{'id':'b','type':'bulleted-list','text':'- not nested'}",
        "{'id':'b','type':'numbered-list','text':'c','richText':'<code>c</code>'}",
        "{'id':'b','type':'code','text':'```\\n**x**\\n<p>'}",
        "{'id':'b','type':'private-note','text':'n',"
            + "'richText':'<span data-size=\\\"large\\\">n</span>'}",
        "{'id':'b','type':'tk-reminder','text':'TK docs',"
            + "'richText':'TK <a href=\\\"https://a.io/\\\">docs</a>'}",
        "{'id':'b','type':'table','rows':[['a | b','*c*'],['','d']]}",
        "{'id':'b','type':'divider'}",
        "{'id':'b','type':'image','assetId':'" + ASSET + "','alt':'[x]','decorative':false}",
        "{'id':'b','type':'url-embed','url':'https://a.io/watch?v=1&t=2'}",
        "{'id':'b','type':'html-embed','html':'<b onclick=x>y</b>','scripts':false,'height':80}");
  }

  /** What get_post shows of a block is enough to write the same block again. */
  @ParameterizedTest
  @MethodSource("editorBlocks")
  void buildsTheStoredBlockAgainFromWhatGetPostShows(String stored) {
    ObjectNode block = json(stored);
    ObjectNode view = McpPostViews.block(block);
    var type = BlockType.of(view.get("type").asText());
    var given = new HashMap<String, Object>();
    view.properties()
        .forEach(
            field -> {
              Object value = JSON.convertValue(field.getValue(), Object.class);
              switch (field.getKey()) {
                case "markdown",
                        "alignment",
                        "dropCap",
                        "url",
                        "html",
                        "height",
                        "assetId",
                        "alt",
                        "decorative" ->
                    given.put(field.getKey(), value);
                case "text" -> given.put("markdown", value);
                case "rows" -> given.put("tableMarkdown", table(field.getValue()));
                default -> {
                  // id, type and what only describes the block
                }
              }
            });
    var values = given.entrySet().stream().flatMap(e -> List.of(e.getKey(), e.getValue()).stream());
    assertEquals(block, create(type, values.toArray()));
    var fields = JSON.convertValue(given, AgentBlocks.Fields.class);
    assertEquals(block, AgentBlocks.update(block, null, fields));
  }

  private static String table(JsonNode rows) {
    var table = new StringBuilder();
    for (int row = 0; row < rows.size(); row++) {
      for (JsonNode cell : rows.get(row)) {
        table.append("| ").append(cell.asText().replaceAll("([\\\\|*])", "\\\\$1")).append(' ');
      }
      table.append("|\n");
      if (row == 0) {
        table.append("|---".repeat(rows.get(0).size())).append("|\n");
      }
    }
    return table.toString();
  }
}
