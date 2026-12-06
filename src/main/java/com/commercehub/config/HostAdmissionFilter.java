package com.commercehub.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class HostAdmissionFilter extends OncePerRequestFilter {
  private static final String LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?";
  private static final String DNS_HOST = LABEL + "(?:[.]" + LABEL + ")*";
  private static final Pattern HOSTNAME = Pattern.compile(DNS_HOST);
  private static final Pattern AUTHORITY = Pattern.compile("(" + DNS_HOST + "|\\[::1\\])(?::([0-9]{1,5}))?");
  private final Set<String> allowedHosts;

  public HostAdmissionFilter(@Value("${COMMERCEHUB_ALLOWED_HOSTS:}") String configuredHosts) {
    Set<String> hosts = new HashSet<>(Set.of("127.0.0.1", "localhost", "[::1]"));
    if (!configuredHosts.isBlank()) {
      for (String entry : configuredHosts.split(",", -1)) {
        String host = entry.strip().toLowerCase(Locale.ROOT);
        if (!"[::1]".equals(host) && (host.length() > 253 || !HOSTNAME.matcher(host).matches())) {
          throw new IllegalArgumentException("COMMERCEHUB_ALLOWED_HOSTS must contain comma-separated hostnames "
              + "without ports");
        }
        hosts.add(host);
      }
    }
    allowedHosts = Set.copyOf(hosts);
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    var headers = request.getHeaders("Host");
    String authority = headers.hasMoreElements() ? headers.nextElement() : containerHost(request);
    if (!headers.hasMoreElements() && isAllowed(authority)) {
      chain.doFilter(request, response);
      return;
    }
    response.setStatus(421);
    response.setHeader("Cache-Control", "no-store");
    response.setContentType("application/json");
    response.getWriter().write("{\"code\":\"HOST_NOT_ALLOWED\"}");
  }

  private static String containerHost(HttpServletRequest request) {
    String name = request.getServerName();
    return "::1".equals(name) ? "[::1]" : name;
  }

  private boolean isAllowed(String authority) {
    if (authority == null || authority.length() > 259) return false;
    var parsed = AUTHORITY.matcher(authority.toLowerCase(Locale.ROOT));
    if (!parsed.matches() || !allowedHosts.contains(parsed.group(1))) return false;
    String port = parsed.group(2);
    return port == null || Integer.parseInt(port) <= 65535;
  }
}
