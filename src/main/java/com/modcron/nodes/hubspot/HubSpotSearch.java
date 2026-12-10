// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.hubspot;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Overloaded;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * HubSpot Search: the records of an object type that match filters, with the properties asked for,
 * sorted, following HubSpot's pages up to a largest record count. A read: it runs also when
 * simulated. The records are held in working memory while they are gathered, so a result over
 * about 4 MiB is refused in words, never cut.
 */
@NodeType(
    id = "hubspot-search",
    name = "HubSpot Search",
    category = "hubspot",
    icon = "brand-hubspot",
    simulateSafe = true,
    description =
        "Searches the records of a HubSpot object type (contacts, companies, deals, tickets or a custom"
            + " object) for each Modcron message: by filters on properties (all of them, or any one),"
            + " by a text HubSpot looks for in its searchable properties, or both; with the properties"
            + " asked for; sorted by one property. It follows HubSpot's pages up to the largest record"
            + " count (100 by default, at most 10,000, which is also all HubSpot gives to one search)."
            + " The result {records, count, total, truncated} is written to the result path; truncated is"
            + " true only when HubSpot has more than the count. A result over about 4 MiB is refused in"
            + " words, never cut. HubSpot answers 5 searches a second to an account: the node keeps to"
            + " it, and a 429 is waited out. HubSpot's search shows a record a few seconds after it was"
            + " made or changed. A read, so it also runs when simulated."
            + Help.NOT_TRIED)
public class HubSpotSearch extends HubSpotNode<HubSpotSearch.Config> {

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.hubspot";

  static final String ALL = "all of the filters";
  static final String ANY = "any one of the filters";

  /** The operators HubSpot's search knows. */
  static final List<String> OPERATORS =
      List.of(
          "EQ", "NEQ", "LT", "LTE", "GT", "GTE", "BETWEEN", "IN", "NOT_IN", "HAS_PROPERTY",
          "NOT_HAS_PROPERTY", "CONTAINS_TOKEN", "NOT_CONTAINS_TOKEN");

  /** What HubSpot takes: 6 filters in a group (all of), 5 groups (any one of). */
  static final int MOST_ALL = 6;

  static final int MOST_ANY = 5;

  static final int DEFAULT_RECORDS = 100;

  /** The most characters of records a result holds: more is refused in words, never cut. */
  static final long RESULT_CHARS = 4L * 1024 * 1024;

  public record Config(
      @Field(
              label = "Account",
              kind = FieldKind.SERVICE,
              serviceType = "hubspot-account",
              required = true,
              help = Help.ACCOUNT)
          String account,
      @Field(
              label = "Object type",
              kind = FieldKind.SELECT,
              required = true,
              options = {Objects.CONTACTS, Objects.COMPANIES, Objects.DEALS, Objects.TICKETS, Objects.CUSTOM},
              defaultValue = "\"" + Objects.CONTACTS + "\"",
              help = Help.OBJECT_TYPE)
          String objectType,
      @Field(
              label = "Custom object",
              templates = true,
              showWhen = "objectType=" + Objects.CUSTOM,
              help = Help.CUSTOM_OBJECT)
          String customObject,
      @Field(
              label = "Text",
              templates = true,
              help =
                  "Optional. A text HubSpot looks for in the searchable properties of the object type"
                      + " (names, e-mail addresses, phone numbers, domains ...). Used together with the"
                      + " filters. May use {{path}}.")
          String text,
      @Field(
              label = "A record matches",
              kind = FieldKind.SELECT,
              options = {ALL, ANY},
              defaultValue = "\"" + ALL + "\"",
              help =
                  "all of the filters: a record must pass every filter (HubSpot takes at most 6). any one"
                      + " of the filters: passing one is enough (at most 5 filters).")
          String match,
      @Field(
              label = "Filters",
              kind = FieldKind.ROWS,
              help =
                  "Optional. Each filter tests one property: EQ, NEQ, LT, LTE, GT, GTE, BETWEEN (from Value"
                      + " to Value to), IN and NOT_IN (several values, separated by commas),"
                      + " HAS_PROPERTY and NOT_HAS_PROPERTY (no value), CONTAINS_TOKEN and"
                      + " NOT_CONTAINS_TOKEN (a word, * may stand for any characters). Dates are"
                      + " given as a time in milliseconds or as 2026-12-08T10:00:00Z.")
          List<Filter> filters,
      @Field(
              label = "Properties",
              kind = FieldKind.LIST,
              help =
                  "Optional. The internal names of the properties to return. Empty returns HubSpot's"
                      + " standard few for the object type.")
          List<String> properties,
      @Field(
              label = "Sort by",
              help = "Optional. The internal name of the property to sort by (createdate, hs_object_id ...). HubSpot sorts by one property.")
          String sortBy,
      @Field(
              label = "Sort direction",
              kind = FieldKind.SELECT,
              options = {"ascending", "descending"},
              defaultValue = "\"ascending\"",
              help = "Smallest first, or largest first.")
          String sortDirection,
      @Field(
              label = "Largest record count",
              kind = FieldKind.NUMBER,
              defaultValue = "100",
              help =
                  "The most records to return, 1 to 10,000 (HubSpot gives 100 a page and the node follows"
                      + " the pages; 10,000 is the most HubSpot gives to one search). If HubSpot has more, the"
                      + " result says truncated: true (only then; a whole result says false). The records are"
                      + " held in the server's working memory: a result over about 4 MiB is refused in words"
                      + " (ask for fewer records or fewer properties), never cut.")
          Integer maxRecords,
      @Field(
              label = "Result path",
              kind = FieldKind.PATH,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where the result is written: {records, count, total, truncated}. Must be under payload.")
          String resultPath) {}

  /** One filter. */
  public record Filter(
      @Field(label = "Property", required = true, templates = true, help = "The internal name of the property. May use {{path}}.")
          String property,
      @Field(
              label = "Operator",
              kind = FieldKind.SELECT,
              required = true,
              options = {
                "EQ", "NEQ", "LT", "LTE", "GT", "GTE", "BETWEEN", "IN", "NOT_IN", "HAS_PROPERTY",
                "NOT_HAS_PROPERTY", "CONTAINS_TOKEN", "NOT_CONTAINS_TOKEN"
              },
              defaultValue = "\"EQ\"",
              help = "How the property is tested.")
          String operator,
      @Field(
              label = "Value",
              templates = true,
              help =
                  "What to compare with (for IN and NOT_IN, several separated by commas; for BETWEEN, the"
                      + " lower end). Not used by HAS_PROPERTY and NOT_HAS_PROPERTY. May use {{path}}.")
          String value,
      @Field(label = "Value to", templates = true, help = "For BETWEEN: the upper end. May use {{path}}.")
          String valueTo) {}

  @Override
  protected String account(Config c) {
    return c.account();
  }

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    Support.checkResultPath(c.resultPath(), problems);
    Support.checkTemplate("text", c.text(), problems);
    Objects.check("objectType", c.objectType(), c.customObject(), "customObject", problems);
    if (c.maxRecords() != null && (c.maxRecords() < 1 || c.maxRecords() > HubSpotApi.SEARCH_LIMIT)) {
      problems.add(Problem.error("maxRecords", "From 1 to " + String.format("%,d", HubSpotApi.SEARCH_LIMIT) + " records."));
    }
    if (!Support.blank(c.match()) && !List.of(ALL, ANY).contains(c.match())) {
      problems.add(Problem.error("match", "Not one of: " + ALL + ", " + ANY + "."));
    }
    List<Filter> fs = c.filters() == null ? List.of() : c.filters();
    int most = ANY.equals(c.match()) ? MOST_ANY : MOST_ALL;
    if (fs.size() > most) {
      problems.add(
          Problem.error(
              "filters",
              "HubSpot takes at most " + most + " filters when " + (most == MOST_ALL ? "all of them" : "any one of them") + " must match."));
    }
    for (Filter f : fs) {
      if (f == null || Support.blank(f.property())) {
        problems.add(Problem.error("filters", "A filter needs the name of a property."));
        continue;
      }
      Support.checkTemplate("filters", f.property(), problems);
      Support.checkTemplate("filters", f.value(), problems);
      Support.checkTemplate("filters", f.valueTo(), problems);
      if (!Support.blank(f.operator()) && !OPERATORS.contains(f.operator())) {
        problems.add(Problem.error("filters", "Not an operator: " + Support.cut(f.operator(), 30) + "."));
      }
    }
    return problems;
  }

  /** The filters of a search, as HubSpot's filterGroups: one group, or one group a filter. */
  static ArrayNode groups(Config c, Message in) throws NodeError {
    ArrayNode groups = Support.F.arrayNode();
    List<Filter> fs = c.filters() == null ? List.of() : c.filters();
    boolean any = ANY.equals(c.match());
    int most = any ? MOST_ANY : MOST_ALL;
    if (fs.size() > most) {
      throw new NodeError(
          "HubSpot takes at most " + most + " filters when " + (any ? "any one" : "all") + " of them must match, and there are " + fs.size());
    }
    ArrayNode one = null;
    int i = 0;
    for (Filter f : fs) {
      i++;
      ObjectNode filter = filter(f, in, i);
      if (any) {
        groups.addObject().putArray("filters").add(filter);
      } else {
        if (one == null) {
          one = groups.addObject().putArray("filters");
        }
        one.add(filter);
      }
    }
    return groups;
  }

  private static ObjectNode filter(Filter f, Message in, int number) throws NodeError {
    String where = "Filter " + number;
    String property = Support.required(f.property(), in, "property in " + where);
    String op = Support.blank(f.operator()) ? "EQ" : f.operator().strip();
    if (!OPERATORS.contains(op)) {
      throw new NodeError(where + ": " + Support.cut(op, 30) + " is not an operator HubSpot knows");
    }
    ObjectNode o = Support.F.objectNode();
    o.put("propertyName", property);
    o.put("operator", op);
    switch (op) {
      case "HAS_PROPERTY", "NOT_HAS_PROPERTY" -> {}
      case "IN", "NOT_IN" -> {
        ArrayNode values = o.putArray("values");
        for (String v : Support.required(f.value(), in, "value in " + where).split(",")) {
          if (!v.isBlank()) {
            values.add(v.strip());
          }
        }
        if (values.isEmpty()) {
          throw new NodeError(where + ": " + op + " needs at least one value");
        }
      }
      case "BETWEEN" -> {
        o.put("value", Support.required(f.value(), in, "value in " + where));
        o.put("highValue", Support.required(f.valueTo(), in, "value to in " + where));
      }
      default -> o.put("value", Support.render(f.value(), in).strip());
    }
    return o;
  }

  @Override
  protected Message run(Message in, NodeHost<Config> host, HubSpotApi api) throws Exception {
    Config c = host.config();
    String type = Objects.api(c.objectType(), c.customObject(), in);
    int most = c.maxRecords() == null ? DEFAULT_RECORDS : c.maxRecords();
    if (most < 1 || most > HubSpotApi.SEARCH_LIMIT) {
      throw new NodeError("Largest record count must be from 1 to " + String.format("%,d", HubSpotApi.SEARCH_LIMIT));
    }
    ObjectNode fixed = Support.F.objectNode();
    ArrayNode groups = groups(c, in);
    if (!groups.isEmpty()) {
      fixed.set("filterGroups", groups);
    }
    String text = Support.text(c.text(), in);
    if (!text.isEmpty()) {
      fixed.put("query", text);
    }
    if (c.properties() != null) {
      ArrayNode ps = fixed.putArray("properties");
      c.properties().stream().filter(p -> !Support.blank(p)).forEach(p -> ps.add(p.strip()));
    }
    if (!Support.blank(c.sortBy())) {
      fixed.putArray("sorts")
          .addObject()
          .put("propertyName", c.sortBy().strip())
          .put("direction", "descending".equals(c.sortDirection()) ? "DESCENDING" : "ASCENDING");
    }
    ArrayNode records = Support.F.arrayNode();
    long total = 0;
    boolean truncated = false;
    long chars = 0;
    String after = null;
    int[] size = {HubSpotApi.PAGE};
    // The records are held in working memory while they are gathered: a lease grown by page.
    try (MemoryLease lease = host.memory().reserve(1024)) {
      while (true) {
        if (!records.isEmpty()) {
          // Records are already held: never wait for room to read more (two searches each holding records and waiting
          // for the other's would stall for the whole time limit). Room for the next page is found at once, or fewer
          // are asked for, or the search is refused in words saying how much it holds.
          long perRecord = Math.max(1, chars / records.size());
          while (true) {
            long pageBytes = perRecord * size[0];
            try (MemoryLease room = host.memory().reserve(MemoryEstimate.bytes(pageBytes) + MemoryEstimate.jsonText(pageBytes))) {
              break; // given back at once: the read takes it, as the kit's reading of the page reserves
            } catch (Overloaded busy) {
              if (size[0] > 1) {
                size[0] = Math.max(1, size[0] / 2);
                continue;
              }
              throw new NodeError(
                  "The search holds "
                      + Support.count(records.size(), "record")
                      + " ("
                      + Support.mib(chars)
                      + " of text) and the server has no working memory for the next page now ("
                      + busy.getMessage()
                      + "). Nothing was changed: ask for fewer records (Largest record count) or fewer properties (Properties),"
                      + " or search again when other nodes have finished",
                  busy);
            }
          }
        }
        ObjectNode body = fixed.deepCopy();
        body.put("limit", Math.min(size[0], most - records.size()));
        if (after != null) {
          body.put("after", after);
        }
        JsonNode page = page(api, type, body);
        long pageChars = page.toString().length();
        chars += pageChars;
        if (chars > RESULT_CHARS) {
          throw new NodeError(
              "The result is over "
                  + Support.mib(RESULT_CHARS)
                  + " after "
                  + Support.count(records.size() + page.path("results").size(), "record")
                  + ", more than a node holds in working memory: ask for fewer records (Largest record"
                  + " count), fewer properties (Properties), or narrower filters, and search for the rest"
                  + " in a second step");
        }
        lease.grow(MemoryEstimate.jsonText(pageChars)); // never waits while holding records: refused in words if there is no room now
        total = page.path("total").asLong(total);
        for (JsonNode r : page.path("results")) {
          if (records.size() < most) {
            records.add(r);
          }
        }
        after = page.path("paging").path("next").path("after").asString(null);
        if (records.size() >= most) {
          truncated = after != null || total > records.size();
          break;
        }
        if (after == null) {
          break;
        }
      }
    }
    ObjectNode result = Support.F.objectNode();
    result.set("records", records);
    result.put("count", records.size());
    result.put("total", Math.max(total, records.size()));
    result.put("truncated", truncated);
    return Support.write(in, c.resultPath(), result);
  }

  private static JsonNode page(HubSpotApi api, String type, ObjectNode body) throws NodeError {
    return api.search(type, body, Objects.doing(type, false));
  }
}
