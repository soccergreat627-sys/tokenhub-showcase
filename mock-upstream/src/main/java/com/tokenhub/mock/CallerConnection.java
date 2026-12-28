package com.tokenhub.mock;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.catalina.Context;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;
import org.apache.coyote.ActionCode;
import org.springframework.boot.tomcat.TomcatContextCustomizer;
import org.springframework.stereotype.Component;

import java.io.IOException;

/**
 * Two things a servlet cannot do with the caller's connection, but Tomcat underneath can:
 * break it off in the middle of an answer, and see without sending anything that the other side has hung up.
 */
@Component
public class CallerConnection implements TomcatContextCustomizer {

    private static final String TOMCAT_REQUEST = "mock.tomcat-request";

    /** Every request passes through here first: keep Tomcat's own request object where the two methods below find it. */
    @Override
    public void customize(Context context) {
        context.getPipeline().addValve(new ValveBase(true) {
            @Override
            public void invoke(Request request, Response response) throws IOException, ServletException {
                request.setAttribute(TOMCAT_REQUEST, request.getCoyoteRequest());
                getNext().invoke(request, response);
            }
        });
    }

    /** A read that does not wait. The whole request has been read already, so the only news can be "connection closed". */
    static boolean hungUp(HttpServletRequest request) {
        org.apache.coyote.Request tomcat = (org.apache.coyote.Request) request.getAttribute(TOMCAT_REQUEST);
        tomcat.action(ActionCode.AVAILABLE, true);
        return tomcat.getAvailable() > 0;
    }

    /** Closes the connection as it is: what was flushed arrives, the end of the answer never does. */
    static void drop(HttpServletRequest request) {
        org.apache.coyote.Request tomcat = (org.apache.coyote.Request) request.getAttribute(TOMCAT_REQUEST);
        tomcat.getResponse().action(ActionCode.CLOSE_NOW, null);
    }
}
