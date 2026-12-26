package exchange.server;

import exchange.core.ClusterStatus;
import exchange.core.ExchangeCore;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

/** Lets a load balancer find the leader, and turns everyone away from the other machines. */
@RestController
class ClusterController {
    private final ExchangeCore core;

    ClusterController(ExchangeCore core) {
        this.core = core;
    }

    /** 200 on the leader and 503 elsewhere. */
    @GetMapping("/api/leader")
    ResponseEntity<Integer> leader() {
        ClusterStatus cluster = core.cluster();
        return ResponseEntity.status(core.leads() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(cluster == null ? 1 : cluster.leader());
    }

    @Component
    static class LeaderOnly extends OncePerRequestFilter {
        private final ExchangeCore core;

        LeaderOnly(ExchangeCore core) {
            this.core = core;
        }

        @Override
        protected boolean shouldNotFilter(HttpServletRequest request) {
            String path = request.getRequestURI();
            return core.leads() || path.equals("/api/leader") || path.equals("/api/system")
                    || !path.startsWith("/api/") && !path.equals("/ws");
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            response.setHeader("Retry-After", "1");
            response.setContentType("application/json");
            response.getWriter().write("""
                    {"code":"NOT_LEADER","message":"Another machine is leading the exchange. Please try again."}""");
        }
    }
}
