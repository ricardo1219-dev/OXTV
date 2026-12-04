package android.content;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.stream.XMLOutputFactory;
import javax.xml.stream.XMLStreamWriter;
import org.w3c.dom.Element;

public interface SharedPreferences {
  Editor edit();
  String getString(String key, String fallback);
  int getInt(String key, int fallback);
  long getLong(String key, long fallback);
  float getFloat(String key, float fallback);
  boolean getBoolean(String key, boolean fallback);
  Set<String> getStringSet(String key, Set<String> fallback);
  Map<String, ?> getAll();
  boolean contains(String key);

  interface Editor {
    Editor putString(String key, String value);
    Editor putInt(String key, int value);
    Editor putLong(String key, long value);
    Editor putFloat(String key, float value);
    Editor putBoolean(String key, boolean value);
    Editor putStringSet(String key, Set<String> value);
    Editor remove(String key);
    Editor clear();
    boolean commit();
    void apply();
  }

  /** Android-compatible preferences in the owning spider context, including its XML backup format. */
  final class Mem implements SharedPreferences {
    private static final Map<Path, Mem> TABLES = new ConcurrentHashMap<>();
    private static final Gson GSON = new Gson();
    private final Path file;
    private JsonObject data;

    public Mem() { this(null); }

    private Mem(Path file) {
      this.file = file;
      try { data = read(); }
      catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public static Mem get(File root, String name) {
      String filename = name.matches("[A-Za-z0-9_.-]{1,100}")
          ? name : UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8)).toString();
      Path file = root.toPath().toAbsolutePath().normalize().resolve("shared_prefs").resolve(filename + ".xml");
      return TABLES.computeIfAbsent(file, Mem::new);
    }

    private JsonObject read() throws IOException {
      return file != null && Files.exists(file) ? readXML() : new JsonObject();
    }

    private JsonObject readXML() throws IOException {
      if (Files.size(file) > 16 * 1024 * 1024) throw new IOException("Shared preferences are too large");
      try (var input = Files.newInputStream(file)) {
        var factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        var map = factory.newDocumentBuilder().parse(input).getDocumentElement();
        if (!"map".equals(map.getTagName())) throw new IOException("Invalid shared preferences");
        var result = new JsonObject();
        for (var node = map.getFirstChild(); node != null; node = node.getNextSibling()) {
          if (!(node instanceof Element entry)) continue;
          String key = entry.getAttribute("name");
          String value = entry.getAttribute("value");
          switch (entry.getTagName()) {
            case "string" -> result.addProperty(key, entry.getTextContent());
            case "int" -> result.addProperty(key, Integer.parseInt(value));
            case "long" -> result.addProperty(key, Long.parseLong(value));
            case "float" -> result.addProperty(key, Float.parseFloat(value));
            case "boolean" -> result.addProperty(key, Boolean.parseBoolean(value));
            case "set" -> {
              var values = new JsonArray();
              for (var item = entry.getFirstChild(); item != null; item = item.getNextSibling()) {
                if (item instanceof Element string && "string".equals(string.getTagName())) values.add(string.getTextContent());
              }
              result.add(key, values);
            }
          }
        }
        return result;
      } catch (Exception e) { throw new IOException("Invalid shared preferences XML", e); }
    }

    private static void writeXML(Path path, JsonObject values) throws IOException {
      try (var output = Files.newOutputStream(path)) {
        XMLStreamWriter xml = XMLOutputFactory.newFactory().createXMLStreamWriter(output, "UTF-8");
        xml.writeStartDocument("UTF-8", "1.0");
        xml.writeStartElement("map");
        for (var field : values.entrySet()) {
          var value = field.getValue();
          if (value.isJsonArray()) {
            xml.writeStartElement("set");
            xml.writeAttribute("name", field.getKey());
            for (var item : value.getAsJsonArray()) {
              xml.writeStartElement("string");
              xml.writeCharacters(item.getAsString());
              xml.writeEndElement();
            }
            xml.writeEndElement();
          } else if (value.isJsonPrimitive()) {
            var item = value.getAsJsonPrimitive();
            if (item.isString()) {
              xml.writeStartElement("string");
              xml.writeAttribute("name", field.getKey());
              xml.writeCharacters(item.getAsString());
              xml.writeEndElement();
            } else {
              String tag = "boolean";
              if (item.isNumber()) {
                Number number = item.getAsNumber();
                tag = number instanceof Long ? "long"
                    : number instanceof Float || number instanceof Double ? "float" : "int";
              }
              xml.writeEmptyElement(tag);
              xml.writeAttribute("name", field.getKey());
              xml.writeAttribute("value", item.getAsString());
            }
          }
        }
        xml.writeEndElement();
        xml.writeEndDocument();
        xml.close();
      } catch (javax.xml.stream.XMLStreamException e) { throw new IOException("Cannot save shared preferences XML", e); }
    }

    private synchronized <T> T get(String key, Class<T> type, T fallback) {
      var value = data.get(key);
      if (value == null || value.isJsonNull()) return fallback;
      if (type == String.class && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())) return fallback;
      if (type == Boolean.class && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean())) return fallback;
      if (Number.class.isAssignableFrom(type) && (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber())) return fallback;
      return GSON.fromJson(value, type);
    }

    @Override public String getString(String key, String fallback) { return get(key, String.class, fallback); }
    @Override public int getInt(String key, int fallback) { return get(key, Integer.class, fallback); }
    @Override public long getLong(String key, long fallback) { return get(key, Long.class, fallback); }
    @Override public float getFloat(String key, float fallback) { return get(key, Float.class, fallback); }
    @Override public boolean getBoolean(String key, boolean fallback) { return get(key, Boolean.class, fallback); }
    @Override public synchronized boolean contains(String key) { return data.has(key); }

    @Override public synchronized Set<String> getStringSet(String key, Set<String> fallback) {
      var value = data.get(key);
      if (value == null || !value.isJsonArray()) return fallback;
      return value.getAsJsonArray().asList().stream().map(v -> v.getAsString()).collect(Collectors.toUnmodifiableSet());
    }

    @Override public synchronized Map<String, ?> getAll() {
      var all = new LinkedHashMap<String, Object>();
      for (String key : data.keySet()) {
        var value = data.get(key);
        if (value.isJsonArray()) all.put(key, getStringSet(key, Set.of()));
        else if (value.isJsonPrimitive()) {
          var item = value.getAsJsonPrimitive();
          if (item.isBoolean()) all.put(key, item.getAsBoolean());
          else if (item.isNumber()) {
            String text = item.getAsString();
            try {
              long number = Long.parseLong(text);
              if (number >= Integer.MIN_VALUE && number <= Integer.MAX_VALUE) all.put(key, (int) number);
              else all.put(key, number);
            } catch (NumberFormatException e) { all.put(key, item.getAsFloat()); }
          } else all.put(key, item.getAsString());
        }
      }
      return all;
    }

    @Override public Editor edit() {
      return new Editor() {
        private final Map<String, Object> changes = new LinkedHashMap<>();
        private boolean clear;

        private Editor put(String key, Object value) { changes.put(key, value); return this; }
        @Override public Editor putString(String key, String value) { return put(key, value); }
        @Override public Editor putInt(String key, int value) { return put(key, value); }
        @Override public Editor putLong(String key, long value) { return put(key, value); }
        @Override public Editor putFloat(String key, float value) { return put(key, value); }
        @Override public Editor putBoolean(String key, boolean value) { return put(key, value); }
        @Override public Editor putStringSet(String key, Set<String> value) { return put(key, value == null ? null : Set.copyOf(value)); }
        @Override public Editor remove(String key) { return put(key, null); }
        @Override public Editor clear() { clear = true; return this; }
        @Override public boolean commit() {
          try { apply(); return true; }
          catch (UncheckedIOException e) { return false; }
        }
        @Override public void apply() {
          Mem.this.apply(clear, changes);
          changes.clear();
          clear = false;
        }
      };
    }

    private synchronized void apply(boolean clear, Map<String, Object> changes) {
      try {
        if (file == null) {
          data = updated(clear ? new JsonObject() : data, changes);
          return;
        }
        Path directory = file.getParent();
        Files.createDirectories(directory);
        Path lock = directory.resolve(file.getFileName() + ".lock");
        try (var channel = FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var ignored = channel.lock()) {
          JsonObject result = updated(clear ? new JsonObject() : read(), changes);
          Path temporary = Files.createTempFile(directory, "prefs-", ".tmp");
          try {
            writeXML(temporary, result);
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
          } finally { Files.deleteIfExists(temporary); }
          data = result;
        }
      } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private JsonObject updated(JsonObject values, Map<String, Object> changes) {
      changes.forEach((key, value) -> {
        if (value == null) values.remove(key);
        else values.add(key, GSON.toJsonTree(value));
      });
      return values;
    }
  }
}
