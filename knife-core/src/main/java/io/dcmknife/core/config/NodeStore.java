package io.dcmknife.core.config;

import io.dcmknife.core.result.ErrorCode;
import io.dcmknife.core.result.KnifeException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

public final class NodeStore {
  private static final int VERSION = 1;
  private final AppPaths paths;

  public NodeStore(AppPaths paths) {
    this.paths = paths;
  }

  public List<Node> list() {
    return List.copyOf(read(file()).values());
  }

  public Optional<Node> find(String name) {
    Node.validateName(name);
    return Optional.ofNullable(read(file()).get(name));
  }

  public Node add(Node node, boolean force) {
    Node.validateName(node.name());
    Path file = file();
    return ConfigFiles.withWriteLock(file, () -> {
      var nodes = read(file);
      if (!force && nodes.containsKey(node.name())) {
        throw new KnifeException(ErrorCode.NODE_EXISTS, node.name());
      }
      nodes.put(node.name(), node);
      save(file, nodes);
      return node;
    });
  }

  public Node remove(String name) {
    Node.validateName(name);
    Path file = file();
    return ConfigFiles.withWriteLock(file, () -> {
      var nodes = read(file);
      Node removed = nodes.remove(name);
      if (removed == null) {
        throw new KnifeException(ErrorCode.NODE_NOT_FOUND, name);
      }
      save(file, nodes);
      return removed;
    });
  }

  public Node update(Node node) {
    Node.validateName(node.name());
    Path file = file();
    return ConfigFiles.withWriteLock(file, () -> {
      var nodes = read(file);
      if (nodes.replace(node.name(), node) == null) {
        throw new KnifeException(ErrorCode.NODE_NOT_FOUND, node.name());
      }
      save(file, nodes);
      return node;
    });
  }

  private Path file() {
    return paths.config().resolve("nodes.json");
  }

  private static LinkedHashMap<String, Node> read(Path file) {
    var nodes = new LinkedHashMap<String, Node>();
    if (Files.notExists(file)) {
      return nodes;
    }
    var contents = ConfigFiles.read(file, NodeFile.class);
    if (contents.version() != VERSION || contents.nodes() == null) {
      throw new KnifeException(ErrorCode.IO_ERROR, "节点配置的版本或结构无效 " + file);
    }
    for (Node node : contents.nodes()) {
      if (node == null || node.name() == null || nodes.putIfAbsent(node.name(), node) != null) {
        throw new KnifeException(ErrorCode.IO_ERROR, "节点配置含缺失或重复的节点名 " + file);
      }
    }
    return nodes;
  }

  private static void save(Path file, LinkedHashMap<String, Node> nodes) {
    ConfigFiles.write(file, new NodeFile(VERSION, List.copyOf(nodes.values())));
  }

  private record NodeFile(int version, List<Node> nodes) {}
}
