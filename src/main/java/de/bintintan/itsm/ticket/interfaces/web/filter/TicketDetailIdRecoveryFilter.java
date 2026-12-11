package de.bintintan.itsm.ticket.interfaces.web.filter;

import jakarta.servlet.*;
import jakarta.servlet.annotation.WebFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.lang3.StringUtils;

import java.io.IOException;
import java.io.PrintWriter;

@WebFilter("/ticket-details.xhtml")
public class TicketDetailIdRecoveryFilter implements Filter {

    @Override
    public void doFilter(ServletRequest req, ServletResponse res, FilterChain chain)
            throws IOException, ServletException {
        HttpServletRequest request = (HttpServletRequest) req;
        HttpServletResponse response = (HttpServletResponse) res;

        boolean isGet = "GET".equalsIgnoreCase(request.getMethod());
        boolean missingId = StringUtils.isBlank(request.getParameter("id"));

        if (isGet && missingId) {
            String contextPath = request.getContextPath();
            response.setContentType("text/html;charset=UTF-8");
            response.setHeader("Cache-Control", "no-store");

            try (PrintWriter out = response.getWriter()) {
                out.println("""
                    <!DOCTYPE html>
                    <html>
                    <head><meta charset="UTF-8"><title>Restoring session...</title></head>
                    <body>
                    <script>
                        const pendingId = sessionStorage.getItem('pendingTicketId');
                        sessionStorage.removeItem('pendingTicketId');
                        if (pendingId) {
                            window.location.replace('%s/ticket-details.xhtml?id=' + encodeURIComponent(pendingId));
                        } else {
                            window.location.replace('%s/tickets.xhtml');
                        }
                    </script>
                    </body>
                    </html>
                    """.formatted(contextPath, contextPath));
            }
            return;
        }

        chain.doFilter(req, res);
    }
}