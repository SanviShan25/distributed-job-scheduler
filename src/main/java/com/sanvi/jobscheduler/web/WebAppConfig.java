package com.sanvi.jobscheduler.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceTransformer;
import org.springframework.web.servlet.resource.ResourceTransformerChain;
import org.springframework.web.servlet.resource.TransformedResource;
import org.springframework.web.util.HtmlUtils;
import org.springframework.web.util.UrlPathHelper;

import com.sanvi.jobscheduler.pulsecheck.AppProperties;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Serves the PulseCheck web app ({@code web/} built into {@code classpath:/static/}, see the Dockerfile).
 *
 * <ul>
 *   <li>{@code /assets/**}: Vite's hashed files, cached for a year ({@code immutable}): a new build has new
 *       file names, so a cached file is never stale.</li>
 *   <li>Everything else: {@code no-cache} (the browser revalidates with the ETag/Last-Modified every time),
 *       so {@code index.html} always points at the current assets after a deploy.</li>
 *   <li>Client routes ({@link WebAppPaths#isClientRoute}) without a file get {@code index.html} with 200, and
 *       the app's router shows the page (or its own "Page not found"). Backend paths never do: a missing API
 *       endpoint stays a JSON 404.</li>
 *   <li>{@code index.html} gets absolute URLs at runtime ({@link PublicUrlTransformer}): link-preview crawlers
 *       don't run JavaScript, and the same image must work on any address.</li>
 * </ul>
 *
 * <p>Spring Boot's default static mapping is turned off ({@code spring.web.resources.add-mappings: false})
 * so this is the only {@code /**} handler.
 */
@Configuration(proxyBeanMethods = false)
@Profile("api")
public class WebAppConfig implements WebMvcConfigurer {
    static final String LOCATION = "classpath:/static/";

    private final AppProperties app;

    WebAppConfig(AppProperties app) {
        this.app = app;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler(WebAppPaths.HASHED_ASSETS_PATTERN)
            .addResourceLocations(LOCATION + "assets/")
            .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable())
            .resourceChain(true)
            .addResolver(new PathResourceResolver());

        registry.addResourceHandler("/**")
            .addResourceLocations(LOCATION)
            .setCacheControl(CacheControl.noCache())
            // No resolver cache here: it would keep one entry per distinct URL, and every made-up path
            // resolves (to index.html), so anyone could grow it without limit.
            .resourceChain(false)
            .addResolver(new SpaFallbackResolver())
            .addTransformer(new PublicUrlTransformer(app.url("")));
    }

    /** "/" has an empty resource path, which the resource handler rejects before any resolver runs. */
    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addViewController("/").setViewName("forward:/index.html");
    }

    static final class SpaFallbackResolver extends PathResourceResolver {
        @Override
        protected Resource getResource(String resourcePath, Resource location) throws IOException {
            Resource file = super.getResource(resourcePath, location);
            if (file != null || !WebAppPaths.isClientRoute(resourcePath)) {
                return file;
            }
            return super.getResource("index.html", location);
        }
    }

    /**
     * Gives {@code index.html} absolute URLs from {@code pulsecheck.app.base-url}: {@code og:image} becomes the base
     * URL plus {@code /og-image.png}, and a canonical link and {@code og:url} (the base URL plus the requested path,
     * never the query: email links carry one-time tokens there) are added before {@code </head>}. Open Graph needs
     * absolute URLs, and crawlers read this HTML without running the app. The web app takes its origin from the
     * canonical link afterwards, so both agree. (They can't be placeholders in the source: Vite would try to bundle
     * a canonical link's {@code href}.)
     */
    static final class PublicUrlTransformer implements ResourceTransformer {
        static final String OG_IMAGE = "<meta property=\"og:image\" content=\"/og-image.png\" />";
        private static final UrlPathHelper PATHS = new UrlPathHelper();

        private final String base;

        PublicUrlTransformer(String baseWithSlash) {
            this.base = baseWithSlash.endsWith("/") ? baseWithSlash.substring(0, baseWithSlash.length() - 1) : baseWithSlash;
        }

        @Override
        public Resource transform(HttpServletRequest request, Resource resource, ResourceTransformerChain chain)
                throws IOException {
            Resource transformed = chain.transform(request, resource);
            if (!"index.html".equals(transformed.getFilename())) {
                return transformed;
            }
            String html = transformed.getContentAsString(StandardCharsets.UTF_8);
            // The originating URI: "/" is forwarded to /index.html, but its canonical URL is "/".
            String path = PATHS.getOriginatingRequestUri(request);
            if (path == null || path.isEmpty() || path.equals("/index.html")) {
                path = "/";
            }
            String pageUrl = HtmlUtils.htmlEscape(base + path);
            html = html.replace(OG_IMAGE,
                "<meta property=\"og:image\" content=\"" + HtmlUtils.htmlEscape(base) + "/og-image.png\" />");
            int head = html.indexOf("</head>");
            if (head >= 0) {
                html = html.substring(0, head) + "  <link rel=\"canonical\" href=\"" + pageUrl + "\" />\n"
                    + "    <meta property=\"og:url\" content=\"" + pageUrl + "\" />\n  " + html.substring(head);
            }
            return new TransformedResource(transformed, html.getBytes(StandardCharsets.UTF_8));
        }
    }
}
