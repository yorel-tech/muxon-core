/*
 * Copyright 2027 Yorel.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.yorel.muxon.plugins;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** What a plugin says about itself. {@link #parse} checks everything that needs no other plugin. */
public record PluginManifest(
    String name,
    String version,
    String displayName,
    int contract,
    String address,
    String image,
    List<Capability> capabilities,
    List<DeclaredPermission> permissions,
    List<Route> routes,
    List<Module> modules,
    Set<String> checkedKinds) {

  /** Capability types in manifests. */
  public static final String API = "api";

  public static final String UI = "ui-extension";
  public static final String DIRECTORY = "directory-reader";
  public static final String EMAIL = "email-sender";
  public static final String USAGE = "usage-reader";
  public static final String CHECK = "request-check";

  public static final Set<String> TYPES =
      Set.of("runtime", "service", "resource-provider", UI, API, DIRECTORY, EMAIL, USAGE, CHECK);

  public static final Set<Integer> SUPPORTED_CONTRACTS = Set.of(1);

  private static final Set<String> RESERVED_KINDS = Set.of("vm");
  private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
  private static final Set<String> WORKLOAD_ROLES = Set.of("workload:operator", "workload:user");
  private static final Map<String, Set<String>> GROUPS =
      Map.of(
          "system-navigation", Set.of("Infrastructure", "Access", "Platform"),
          "tenant-navigation", Set.of("Compute", "Networking", "Access", "Settings"),
          "tenant-tab", Set.of());

  // No dot, so that no plugin can have the name in Muxon's own certificate.
  private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9]*(-[a-z0-9]+)*");
  private static final Pattern ACTION = Pattern.compile("[a-z][a-z0-9_]*(:[a-z][a-z0-9_]*)+");
  private static final Pattern SEGMENT =
      Pattern.compile("[A-Za-z0-9_~-][A-Za-z0-9._~-]*|\\{[a-z][A-Za-z0-9]*}");
  private static final int MAX_NAME = 40;

  /** One entry of {@code spec.capabilities}. */
  public record Capability(
      String type, String name, boolean optional, Map<String, Object> config) {}

  /** A permission that the plugin brings. */
  public record DeclaredPermission(
      String action, String description, boolean tenantScope, Set<String> roles) {}

  /** A route of the plugin's own API. */
  public record Route(String method, String path, boolean tenantScope, String permission) {

    List<String> segments() {
      return List.of(path.substring(1).split("/"));
    }

    /** The values of the path, or empty when it is another one. */
    public Optional<Map<String, String>> match(List<String> path) {
      List<String> own = segments();
      if (own.size() != path.size()) {
        return Optional.empty();
      }
      Map<String, String> values = new LinkedHashMap<>();
      for (int i = 0; i < own.size(); i++) {
        String segment = own.get(i);
        if (segment.startsWith("{")) {
          values.put(segment.substring(1, segment.length() - 1), path.get(i));
        } else if (!segment.equals(path.get(i))) {
          return Optional.empty();
        }
      }
      return Optional.of(values);
    }

    private boolean overlaps(Route other) {
      if (!method.equals(other.method) || tenantScope != other.tenantScope) {
        return false;
      }
      List<String> a = segments();
      List<String> b = other.segments();
      if (a.size() != b.size()) {
        return false;
      }
      for (int i = 0; i < a.size(); i++) {
        if (!a.get(i).startsWith("{") && !b.get(i).startsWith("{") && !a.get(i).equals(b.get(i))) {
          return false;
        }
      }
      return true;
    }

    @Override
    public String toString() {
      return method + " " + path;
    }
  }

  /** A page or tab in the console. */
  public record Module(
      String id,
      String displayName,
      String place,
      String group,
      List<String> requiredPermissions,
      List<String> targetKinds) {}

  /** What is wrong with a manifest. */
  public static final class InvalidManifestException extends RuntimeException {
    private final transient List<String> problems;
    private final boolean incomplete;

    InvalidManifestException(List<String> problems, boolean incomplete) {
      super("The manifest is not valid: " + String.join("; ", problems));
      this.problems = List.copyOf(problems);
      this.incomplete = incomplete;
    }

    public List<String> problems() {
      return problems;
    }

    /** Something required is missing or has the wrong form, rather than a wrong value. */
    public boolean incomplete() {
      return incomplete;
    }
  }

  public static PluginManifest parse(Map<String, Object> manifest) {
    return new Reader().read(manifest);
  }

  public boolean declares(String type) {
    return capabilities.stream().anyMatch(c -> c.type().equals(type));
  }

  private static final class Reader {
    private final List<String> problems = new ArrayList<>();
    private boolean incomplete;

    PluginManifest read(Map<String, Object> manifest) {
      if (manifest == null) {
        missing("the manifest is empty");
        throw failure();
      }
      if (!"platform.io/v1".equals(manifest.get("apiVersion"))) {
        problems.add("apiVersion must be platform.io/v1");
      }
      if (!"Plugin".equals(manifest.get("kind"))) {
        problems.add("kind must be Plugin");
      }
      Map<String, Object> metadata = map(manifest.get("metadata"), "metadata");
      String name = required(metadata, "name", "metadata.name");
      String version = required(metadata, "version", "metadata.version");
      if (name != null && (!NAME.matcher(name).matches() || name.length() > MAX_NAME)) {
        problems.add(
            "metadata.name must be lower-case words joined by hyphens, with at most 40 characters");
      }

      Map<String, Object> spec = map(manifest.get("spec"), "spec");
      int contract = contract(spec.get("contract"));
      String address = text(optionalMap(spec.get("grpc"), "spec.grpc").get("address"));
      String image = text(spec.get("image"));
      if (address != null && image != null) {
        problems.add(
            "spec cannot have both grpc.address and image, which are two deployment modes");
      } else if (address == null && image == null) {
        problems.add("spec needs grpc.address or image");
      }

      List<Capability> capabilities = capabilities(spec.get("capabilities"));
      List<DeclaredPermission> permissions = permissions(spec.get("permissions"));
      List<Route> routes = new ArrayList<>();
      List<Module> modules = new ArrayList<>();
      Set<String> kinds = new LinkedHashSet<>();
      for (Capability capability : capabilities) {
        switch (capability.type()) {
          case API -> routes(capability.config(), permissions, routes);
          case UI -> modules(capability.config(), modules);
          case CHECK -> kinds(capability.config(), kinds);
          default -> {}
        }
      }
      if (!problems.isEmpty()) {
        throw failure();
      }
      String displayName = text(metadata.get("displayName"));
      return new PluginManifest(
          name,
          version,
          displayName == null ? name : displayName,
          contract,
          address,
          image,
          List.copyOf(capabilities),
          List.copyOf(permissions),
          List.copyOf(routes),
          List.copyOf(modules),
          Set.copyOf(kinds));
    }

    private InvalidManifestException failure() {
      return new InvalidManifestException(problems, incomplete);
    }

    private void missing(String problem) {
      incomplete = true;
      problems.add(problem);
    }

    private int contract(Object value) {
      if (value == null) {
        return 1;
      }
      if (value instanceof Number number && number.intValue() == number.doubleValue()) {
        return number.intValue();
      }
      problems.add("spec.contract must be a whole number");
      return 0;
    }

    private List<Capability> capabilities(Object value) {
      List<Capability> found = new ArrayList<>();
      List<Map<String, Object>> entries = maps(value, "spec.capabilities");
      if (value == null || entries.isEmpty()) {
        missing("spec.capabilities needs at least one entry");
      }
      Set<String> seen = new HashSet<>();
      for (Map<String, Object> entry : entries) {
        String type = text(entry.get("type"));
        if (type == null || !TYPES.contains(type)) {
          problems.add("'" + type + "' is not a capability type. Allowed: " + sorted(TYPES));
          continue;
        }
        String name = text(entry.get("name"));
        if (!seen.add(type + "/" + name)) {
          problems.add("the capability " + type + " is declared twice");
        }
        Map<String, Object> config = optionalMap(entry.get("config"), type + ".config");
        if ("resource-provider".equals(type)) {
          reserved(entry.get("kinds"));
          reserved(config.get("kinds"));
        }
        found.add(
            new Capability(
                type,
                name == null ? type : name,
                Boolean.TRUE.equals(entry.get("optional")),
                config));
      }
      for (String once : List.of(API, UI, CHECK)) {
        if (found.stream().filter(c -> c.type().equals(once)).count() > 1) {
          problems.add("the capability " + once + " can be declared only once");
        }
      }
      return found;
    }

    private void reserved(Object kinds) {
      if (kinds instanceof List<?> list) {
        list.stream()
            .filter(RESERVED_KINDS::contains)
            .forEach(k -> problems.add("the kind '" + k + "' is reserved for Muxon"));
      }
    }

    private List<DeclaredPermission> permissions(Object value) {
      List<DeclaredPermission> found = new ArrayList<>();
      Set<String> seen = new HashSet<>();
      for (Map<String, Object> entry : maps(value, "spec.permissions")) {
        String action = text(entry.get("action"));
        if (action == null || !ACTION.matcher(action).matches()) {
          problems.add("'" + action + "' is not a permission, such as report:read");
          continue;
        }
        if (!seen.add(action)) {
          problems.add("the permission " + action + " is declared twice");
        }
        boolean tenantScope = tenantScope(entry.get("scope"), "the permission " + action);
        Set<String> roles = new LinkedHashSet<>(texts(entry.get("roles"), action + ".roles"));
        if (!WORKLOAD_ROLES.containsAll(roles) || (!roles.isEmpty() && !tenantScope)) {
          problems.add(
              "the permission "
                  + action
                  + " can name only the roles "
                  + sorted(WORKLOAD_ROLES)
                  + ", and only with the scope TENANT");
        }
        String description = text(entry.get("description"));
        if (description == null) {
          problems.add("the permission " + action + " has no description");
        }
        found.add(new DeclaredPermission(action, description, tenantScope, Set.copyOf(roles)));
      }
      return found;
    }

    private boolean tenantScope(Object value, String what) {
      String scope = text(value);
      if (!"SYSTEM".equals(scope) && !"TENANT".equals(scope)) {
        problems.add(what + " needs the scope SYSTEM or TENANT");
      }
      return "TENANT".equals(scope);
    }

    private void routes(
        Map<String, Object> config, List<DeclaredPermission> permissions, List<Route> routes) {
      List<Map<String, Object>> entries = maps(config.get("routes"), "api.config.routes");
      if (entries.isEmpty()) {
        problems.add("the capability api has no routes");
      }
      for (Map<String, Object> entry : entries) {
        String method = text(entry.get("method"));
        String path = text(entry.get("path"));
        if (method == null || !METHODS.contains(method.toUpperCase(Locale.ROOT))) {
          problems.add("the route " + path + " has no valid method");
          continue;
        }
        if (!validPath(path)) {
          problems.add("'" + path + "' is not a path, such as /items/{id}");
          continue;
        }
        boolean tenantScope = tenantScope(entry.get("scope"), "the route " + path);
        String permission = text(entry.get("permission"));
        boolean own =
            permissions.stream()
                .anyMatch(p -> p.action().equals(permission) && p.tenantScope() == tenantScope);
        if (!own) {
          problems.add(
              "the route "
                  + path
                  + " needs a permission of this plugin with the same scope, not "
                  + permission);
        }
        Route route = new Route(method.toUpperCase(Locale.ROOT), path, tenantScope, permission);
        routes.stream()
            .filter(route::overlaps)
            .forEach(other -> problems.add("the routes " + other + " and " + route + " overlap"));
        routes.add(route);
      }
    }

    private static boolean validPath(String path) {
      return path != null
          && path.length() > 1
          && path.startsWith("/")
          && !path.endsWith("/")
          && List.of(path.substring(1).split("/", -1)).stream()
              .allMatch(s -> SEGMENT.matcher(s).matches());
    }

    private void modules(Map<String, Object> config, List<Module> modules) {
      for (Map<String, Object> entry : maps(config.get("modules"), "ui-extension.config.modules")) {
        String id = text(entry.get("id"));
        if (id == null || !id.matches("[a-z0-9][a-z0-9.-]{0,99}")) {
          problems.add("'" + id + "' is not the ID of a module");
          continue;
        }
        if (modules.stream().anyMatch(m -> m.id().equals(id))) {
          problems.add("the module " + id + " is declared twice");
        }
        String place = text(entry.get("place"));
        String group = text(entry.get("group"));
        List<String> kinds = texts(entry.get("targetKinds"), id + ".targetKinds");
        if (place == null && kinds.isEmpty()) {
          problems.add("the module " + id + " needs a place or targetKinds");
        } else if (place != null && !GROUPS.containsKey(place)) {
          problems.add(
              "the module " + id + " has no valid place. Allowed: " + sorted(GROUPS.keySet()));
        } else if (place != null) {
          Set<String> groups = GROUPS.get(place);
          boolean fits = groups.isEmpty() ? group == null : group != null && groups.contains(group);
          if (!fits) {
            problems.add(
                "the module "
                    + id
                    + (groups.isEmpty()
                        ? " is a tab and has no group"
                        : " needs one of the groups " + sorted(groups)));
          }
        }
        String displayName = text(entry.get("displayName"));
        modules.add(
            new Module(
                id,
                displayName == null ? id : displayName,
                place,
                group,
                texts(entry.get("requiredPermissions"), id + ".requiredPermissions"),
                kinds));
      }
    }

    private void kinds(Map<String, Object> config, Set<String> kinds) {
      kinds.addAll(texts(config.get("kinds"), "request-check.config.kinds"));
      if (kinds.isEmpty()) {
        problems.add("the capability request-check names no kinds of request");
      }
    }

    private String required(Map<String, Object> from, String key, String what) {
      String value = text(from.get(key));
      if (value == null) {
        missing(what + " is missing");
      }
      return value;
    }

    private Map<String, Object> map(Object value, String what) {
      if (value == null) {
        missing(what + " is missing");
        return Map.of();
      }
      return optionalMap(value, what);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> optionalMap(Object value, String what) {
      if (value == null) {
        return Map.of();
      }
      if (value instanceof Map<?, ?> map) {
        return (Map<String, Object>) map;
      }
      missing(what + " must be an object");
      return Map.of();
    }

    private List<Map<String, Object>> maps(Object value, String what) {
      if (value == null) {
        return List.of();
      }
      if (!(value instanceof List<?> list)) {
        missing(what + " must be a list");
        return List.of();
      }
      return list.stream().map(entry -> optionalMap(entry, "each entry of " + what)).toList();
    }

    private List<String> texts(Object value, String what) {
      if (value == null) {
        return List.of();
      }
      if (!(value instanceof List<?> list)) {
        missing(what + " must be a list");
        return List.of();
      }
      return list.stream().filter(Objects::nonNull).map(Object::toString).toList();
    }

    private static String text(Object value) {
      return value == null || value.toString().isBlank() ? null : value.toString().strip();
    }

    private static List<String> sorted(Set<String> values) {
      return values.stream().sorted().toList();
    }
  }
}
