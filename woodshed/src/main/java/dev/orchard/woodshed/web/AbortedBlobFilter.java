package dev.orchard.woodshed.web;

import dev.orchard.woodshed.pull.BlobService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.connector.ClientAbortException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Cuts off a response that {@link BlobService} gave up on, without the stack trace and error page that the
 * exception would otherwise bring. It is a filter because Spring MVC, inside which the controller runs, takes a
 * {@link ClientAbortException} to mean that the client has gone and completes the response instead.
 */
@Component
class AbortedBlobFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AbortedBlobFilter.class);

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } catch (ServletException e) {
            if (!(e.getCause() instanceof BlobService.BlobAbortedException aborted)) {
                throw e;
            }
            log.warn(aborted.getMessage());
            // Tomcat closes the connection for this one, and logs nothing.
            throw new ClientAbortException(aborted.getMessage());
        }
    }
}
