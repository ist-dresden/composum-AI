package com.composum.ai.aem.core.impl;

import com.composum.ai.aem.core.impl.autotranslate.AITranslatePropertyWrapper;
import static com.composum.ai.aem.core.impl.autotranslate.AITranslatePropertyWrapper.isAiTranslateProperty;
import com.composum.ai.aem.core.impl.autotranslate.AutoTranslateConfigService;
import static com.composum.ai.aem.core.impl.autotranslate.AutoTranslateConfigServiceImpl.isHeuristicallyTranslatableProperty;
import com.composum.ai.backend.base.util.JsonUtil;
import com.day.cq.replication.ReplicationActionType;
import com.day.cq.replication.Replicator;
import com.day.cq.wcm.api.Page;
import com.day.cq.wcm.api.PageManager;
import com.day.cq.wcm.api.WCMException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.collections4.IteratorUtils;
import org.apache.commons.collections4.iterators.IteratorChain;
import org.apache.commons.lang3.StringUtils;
import org.apache.jackrabbit.JcrConstants;
import org.apache.sling.api.SlingHttpServletRequest;
import org.apache.sling.api.SlingHttpServletResponse;
import org.apache.sling.api.resource.ModifiableValueMap;
import org.apache.sling.api.resource.Resource;
import org.apache.sling.api.resource.ResourceResolver;
import org.apache.sling.api.resource.ValueMap;
import org.apache.sling.api.servlets.HttpConstants;
import org.apache.sling.api.servlets.ServletResolverConstants;
import org.apache.sling.api.servlets.SlingAllMethodsServlet;
import org.osgi.framework.Constants;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Reference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.jcr.Node;
import javax.jcr.Session;
import javax.servlet.Servlet;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.Reader;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Servlet with functionality for the bulk replace tool.
 * <p>
 * Operations:
 * 1. Search:
 * - POST (operation=search)
 * Parameters:
 * • rootPath: absolute page path to start search (e.g. /content/site/en)
 * • term: literal search text
 * Response: 202 Accepted with JSON payload {"jobId": "<uuid>"}.
 * Note: The search parameters are stored in an internal LinkedHashMap (only the last 10 operations are kept).
 * <p>
 * - GET (operation=search, jobId=<uuid>)
 * Streams search results as text/event-stream based on the stored parameters.
 * <p>
 * 2. Replace:
 * - POST (operation=replace)
 * Parameters:
 * • rootPath, term, replacement, target (see bulkreplace.md)
 * Response: JSON indicating replace result.
 */
@Component(service = Servlet.class,
        property = {
                Constants.SERVICE_DESCRIPTION + "=Composum AI Bulk Replace Servlet",
                ServletResolverConstants.SLING_SERVLET_PATHS + "=/bin/cpm/ai/bulkreplace",
                ServletResolverConstants.SLING_SERVLET_METHODS + "=" + HttpConstants.METHOD_POST
        })
public class BulkReplaceServlet extends SlingAllMethodsServlet {

    private static final Logger LOG = LoggerFactory.getLogger(BulkReplaceServlet.class);
    private static final ObjectMapper objectMapper = JsonUtil.newObjectMapper();
    /**
     * The number of characters surrounding the match that are put into an excerpt.
     */
    private static final int SURROUNDING_CHARS = 40;
    /**
     * Random marker for start of found string, will be replaced by span tag later.
     */
    private static final String STARTMARKER = "kASDjkSD";
    private static final String STARTMARKER_REPLACEMENT = "<span class=\"foundsearchstringmarker\">";
    /**
     * Random marker for end of found string, will be replaced by span tag later.
     */
    private static final String ENDMARKER = "cAkE8LkHJG";
    private static final String ENDMARKER_REPLACEMENT = "</span>";
    /**
     * pattern of non-replaceable property names
     */
    public static final Pattern NON_REPLACEABLE_PATTERN = Pattern
            .compile("^(rep:|sling:|cq:|jcr:(primary|mixin|create|last|.*[Vv]ersion|uuid)).*");


    @Reference
    private AutoTranslateConfigService configService;

    @Reference
    private Replicator replicator;

    /**
     * HashMap to store the last 10 search job parameters (jobId -> parameters)
     */
    private static final Map<String, SearchParams> jobMap =
            Collections.synchronizedMap(
                    new LinkedHashMap<String, SearchParams>() {
                        @Override
                        protected boolean removeEldestEntry(Map.Entry<String, SearchParams> eldest) {
                            return size() > 10;
                        }
                    });

    /**
     * Handles POST requests for search and replace operations.
     *
     * @param request  the SlingHttpServletRequest, not null
     * @param response the SlingHttpServletResponse, not null
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected void doPost(@Nonnull SlingHttpServletRequest request, @Nonnull SlingHttpServletResponse response)
            throws IOException {
        try {
            String operation = request.getParameter("operation");
            if ("search".equals(operation)) {
                handleSearchPOST(request, response);
            } else if ("replace".equals(operation)) {
                handleReplace(request, response);
            } else {
                response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST, "Invalid operation");
            }
        } catch (Exception e) {
            LOG.error("Error during POST operation", e);
            response.sendError(SlingHttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            response.getWriter().println("Error during POST operation: " + e);
        }
    }

    /**
     * Remembers the search request at a random jobID and returns that, since streaming only supports GET, which is done later.
     *
     * @param request  the SlingHttpServletRequest, not null
     * @param response the SlingHttpServletResponse, not null
     * @throws IOException if an I/O error occurs
     */
    private void handleSearchPOST(SlingHttpServletRequest request, SlingHttpServletResponse response) throws IOException {
        // Operation: search (start job)
        // Required parameters: rootPath, term
        SearchParams params = new SearchParams();
        params.rootPath = request.getParameter("rootPath");
        params.multiRoot = request.getParameter("multiRoot");
        params.term = request.getParameter("term");
        params.allProps = StringUtils.isNotBlank(request.getParameter("allProps"));

        if (!params.rootPath.startsWith("/content") ||
                (!params.rootPath.matches("/content/[^/]+/.*") && StringUtils.isBlank(params.multiRoot))) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            response.getWriter().println("Invalid rootPath - should be /content and at least level 3.");
            return;
        }
        if (StringUtils.isBlank(params.rootPath) || StringUtils.isBlank(params.term)) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            response.getWriter().println("Required parameters: rootPath, term");
            return;
        }
        // Generate a new jobId and store the parameters in the jobMap (only last 10 jobs kept)
        String jobId = UUID.randomUUID().toString();
        jobMap.put(jobId, params);
        response.setStatus(202);
        response.setContentType("application/json");
        response.getWriter().write("{\"jobId\":\"" + jobId + "\"}");
    }

    /**
     * Handles GET requests to stream search results: the second step that does the actual search.
     *
     * @param request  the SlingHttpServletRequest, not null
     * @param response the SlingHttpServletResponse, not null
     * @throws IOException if an I/O error occurs
     */
    @Override
    protected void doGet(@Nonnull SlingHttpServletRequest request, @Nonnull SlingHttpServletResponse response)
            throws IOException {
        try {
            String operation = request.getParameter("operation");
            if ("search".equals(operation)) {
                String jobId = request.getParameter("jobId");
                if (StringUtils.isBlank(jobId)) {
                    response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST);
                    response.getWriter().println("Missing jobId");
                    return;
                }
                SearchParams params = jobMap.get(jobId);
                if (params == null) {
                    response.sendError(SlingHttpServletResponse.SC_NOT_FOUND);
                    response.getWriter().println("JobId not found.");
                    return;
                }
                streamSearchResults(params, request, response);
            } else {
                response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST);
                response.getWriter().println("Invalid operation.");
            }
        } catch (Exception e) {
            LOG.error("Error during GET operation", e);
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            response.getWriter().println("Error during GET operation: " + e);
        }
    }

    /**
     * Determines the search roots based on the provided root path and multi-root pattern.
     * If a multi-root pattern is specified, resources matching the pattern within the root path
     * are added to the collection. Otherwise, the root resource itself is added.
     *
     * @param resolver the resource resolver used to access resources
     * @param params   the search parameters containing the root path and multi-root pattern
     * @return a collection of resources that represent the determined search roots
     */
    protected Collection<Resource> determineSearchRoots(@Nonnull final ResourceResolver resolver,
                                                        @Nonnull final SearchParams params) {
        final List<Resource> resources = new ArrayList<>();
        Resource rootResource = resolver.getResource(params.rootPath);
        if (rootResource != null) {
            if (StringUtils.isNotBlank(params.multiRoot)) {
                final Pattern pattern = Pattern.compile(params.multiRoot);
                for (Resource resource : rootResource.getChildren()) {
                    Matcher matcher = pattern.matcher(resource.getPath());
                    if (matcher.find()) {
                        resources.add(resource);
                    } else {
                        for (Resource child : resource.getChildren()) {
                            matcher = pattern.matcher(child.getPath());
                            if (matcher.find()) {
                                resources.add(child);
                            }
                        }
                    }
                }
            } else {
                resources.add(rootResource);
            }
        }
        return resources;
    }

    /**
     * Streams search results using stored parameters.
     *
     * @param params   the search parameters, not null
     * @param request  the SlingHttpServletRequest, not null
     * @param response the SlingHttpServletResponse, not null
     * @throws IOException if an I/O error occurs during streaming
     */
    private void streamSearchResults(@Nonnull SearchParams params,
                                     @Nonnull SlingHttpServletRequest request,
                                     @Nonnull SlingHttpServletResponse response) throws IOException {
        Pattern termsPattern = whitespaceLenientPattern(params.term);

        ResourceResolver resolver = request.getResourceResolver();
        Collection<Resource> rootResources = determineSearchRoots(resolver, params);
        if (rootResources.isEmpty()) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            response.getWriter().println("Root path not found.");
            return;
        }

        response.setContentType("text/event-stream");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache");

        AtomicInteger totalPages = new AtomicInteger(0);
        AtomicInteger totalMatches = new AtomicInteger(0);

        try {
            PageManager pageManager = resolver.adaptTo(PageManager.class);
            if (pageManager == null) {
                throw new ServletException("Could not get PageManager");
            }

            IteratorChain<Resource> candidatePages = new IteratorChain<>();

            for (Resource rootResource : rootResources) {
                candidatePages.addIterator(IteratorUtils.singletonIterator(rootResource));
                // For CJK languages, jcr:contains may not tokenize properly, so get all pages and filter in Java
                if (containsCJKCharacters(params.term)) {
                    String xpath = "/jcr:root" + rootResource.getPath() + "//element(*, cq:Page)";
                    candidatePages.addIterator(resolver.findResources(xpath, "xpath"));
                } else {
                    String xpath = "/jcr:root" + rootResource.getPath() + "//element(*, cq:Page)[jcr:contains(., '" + params.term.replaceAll("['\"]", "") + "')]";
                    candidatePages.addIterator(resolver.findResources(xpath, "xpath"));
                    // That Xpath doesn't find the root page, so add it explicitly.
                    // Also: caution - the /oak:index/cqPageLucene is just to depth 4, so this might actually fail to find some pages. :-(
                    // But the speed is hugely better, so we risk that.
                }
            }

            while (candidatePages.hasNext()) {
                Resource candidate = candidatePages.next();
                Page candidatePage = pageManager.getPage(candidate.getPath());
                if (candidatePage != null) {
                    List<Match> matches = new ArrayList<>();
                    Resource contentResource = candidatePage.getContentResource();
                    if (contentResource != null) {
                        findMatchesInResource(contentResource, "", termsPattern, params, matches);
                    }
                    if (!matches.isEmpty()) {
                        totalPages.incrementAndGet();
                        totalMatches.addAndGet(matches.size());
                        SearchPageResponse pageEvent = new SearchPageResponse();
                        pageEvent.page = candidatePage.getPath();
                        pageEvent.matches = matches;
                        sendEvent(response, "page", objectMapper.writeValueAsString(pageEvent));
                    }
                }
            }

            SummaryResponse summary = new SummaryResponse();
            summary.pages = totalPages.get();
            summary.matches = totalMatches.get();
            sendEvent(response, "summary", objectMapper.writeValueAsString(summary));

        } catch (Exception e) {
            LOG.error("Error during search operation", e);
            response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            response.getWriter().println("Error during search operation: " + e.getMessage());
        }
    }

    /**
     * Recursively finds matches in the given resource and its children.
     *
     * @param resource    the resource to search, not null
     * @param parentPath  the parent path as a string
     * @param termPattern the pattern to replace, not null
     * @param matches     the list to add found matches, not null
     */
    private void findMatchesInResource(@Nonnull Resource resource,
                                       String parentPath,
                                       @Nonnull Pattern termPattern,
                                       @Nonnull SearchParams searchParams,
                                       @Nonnull List<Match> matches) {
        ValueMap properties = resource.getValueMap();
        String componentPath = StringUtils.isNotEmpty(parentPath)
                ? parentPath + "/" + resource.getName() : resource.getName();
        if (componentPath.startsWith("jcr:content/")) {
            componentPath = componentPath.substring(componentPath.indexOf("jcr:content/") + "jcr:content/".length());
        }

        for (String propertyName : replaceableAttributes(resource, searchParams)) {
            Object value = properties.get(propertyName);
            if (value instanceof String) {
                findMatchesInString(componentPath, propertyName, (String) value, termPattern, matches);
            }
        }

        for (Resource child : resource.getChildren()) {
            findMatchesInResource(child, componentPath, termPattern, searchParams, matches);
        }
    }

    /**
     * Identifies and returns a list of replaceable attributes for a given resource.
     * The method utilizes the translation attribute recognition from the AI translation
     * service to determine attributes suitable for search and replace operations.
     *
     * @param resource the resource whose attributes are to be evaluated for replacement;
     *                 accepts null if the resource is not applicable
     * @return a list of attributes deemed replaceable, never null
     */
    private @Nonnull List<String> replaceableAttributes(@Nullable Resource resource,
                                                        @Nonnull SearchParams searchParams) {
        // we re-use the recognition of translateable attributes from the AI translation since this is
        // very much what we want for search and replace, though that's not entirely without risk in case of future changes.
        return configService.translateableAttributes(resource,
                /* AutoTranslateConfigServiceImpl::isHeuristicallyTranslatableProperty // is filtering links and paths */
                (key, value) -> searchParams.allProps
                        ? (!NON_REPLACEABLE_PATTERN.matcher(key).matches() && !isAiTranslateProperty(key))
                        : isHeuristicallyTranslatableProperty(key, value));
    }

    /**
     * Searches for matches of the specified pattern within a given string and adds them to the list of matches.
     *
     * @param componentPath the path of the component being searched
     * @param propertyName  the name of the property being evaluated
     * @param stringValue   the string value in which to search for matches
     * @param termPattern   the pattern used to identify matches in the string
     * @param matches       the list that will contain the matches found
     */
    private void findMatchesInString(@Nonnull String componentPath,
                                     @Nonnull String propertyName,
                                     @Nonnull String stringValue,
                                     @Nonnull Pattern termPattern,
                                     @Nonnull List<Match> matches) {
        if (termPattern.matcher(stringValue).find()) {
            Match m = new Match();
            m.componentPath = componentPath;
            m.property = propertyName;
            m.excerpt = createExcerpt(stringValue, termPattern, SURROUNDING_CHARS);
            // Count the number of occurrences in this property
            m.occurrenceCount = countMatches(stringValue, termPattern);
            matches.add(m);
        }
    }

    /**
     * Creates an excerpt from the given text around the search term.
     *
     * @param text        the full text, not null
     * @param termPattern a pattern matching the search term, not null
     * @return an excerpt of the text surrounding the term
     */
    @Nonnull
    protected String createExcerpt(@Nonnull String text, @Nonnull Pattern termPattern, int surroundingChars) {
        String textWithMarkers = text.replaceAll(termPattern.pattern(), STARTMARKER + "$0" + ENDMARKER);
        textWithMarkers = toPlaintext(textWithMarkers);
        Pattern textWithMarkersPattern = Pattern.compile(
                Pattern.quote(STARTMARKER) + ".*?" + Pattern.quote(ENDMARKER), Pattern.DOTALL);
        String result = abbreviateSurroundings(textWithMarkers, textWithMarkersPattern, surroundingChars);
        return result.replace(STARTMARKER, STARTMARKER_REPLACEMENT)
                .replace(ENDMARKER, ENDMARKER_REPLACEMENT);
    }

    /**
     * Creates an excerpt from the given text around the search term.
     *
     * @param text        the full text, not null
     * @param termPattern a pattern matching the search term, not null
     * @return an excerpt of the text surrounding the term
     */
    @Nonnull
    protected String abbreviateSurroundings(@Nonnull String text, @Nonnull Pattern termPattern, int surroundingChars) {
        Matcher m = termPattern.matcher(text);
        if (m.find()) {
            StringBuilder buf = new StringBuilder();
            int lastEnd = 0;
            do {
                int start = m.start();
                if (buf.length() == 0) {
                    buf.append(StringUtils.abbreviate(text.substring(0, start), start - 1, surroundingChars));
                } else {
                    buf.append(StringUtils.abbreviateMiddle(text.substring(lastEnd, start), "...\n...", 2 * surroundingChars));
                }
                buf.append(text, start, m.end());
                lastEnd = m.end();
            } while (m.find());
            buf.append(StringUtils.abbreviate(text.substring(lastEnd), surroundingChars));
            return buf.toString();
        } else {
            return "";
        }
    }

    /**
     * Opening or closing HTML tag inclusive attributes.
     */
    private static final String HTML_TAG_PATTERN = "</?[a-zA-Z][^<>]*>";

    /**
     * Use Jsoup to create plaintext from HTML. We assume it's HTML if it starts with < and ends with > , trimmed.
     */
    protected String toPlaintext(String text) {
        if (text.contains("<") && text.contains(">")) {
            return StringUtils.strip(text.replaceAll(HTML_TAG_PATTERN, ""));
        }
        return text;
    }

    /**
     * Counts the number of matches of a pattern in the given text.
     *
     * @param text    the text to search in
     * @param pattern the pattern to count matches for
     * @return the number of matches found
     */
    private int countMatches(String text, Pattern pattern) {
        if (text == null || pattern == null) {
            return 0;
        }

        int count = 0;
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            count++;
        }
        return count;
    }

    /**
     * Checks if a string contains non-Latin characters that may not be properly tokenized by Lucene.
     * Includes: CJK (Chinese, Japanese, Korean), Arabic, Hebrew, Thai, and other languages.
     */
    protected boolean containsCJKCharacters(@Nonnull String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) ||  // CJK Unified Ideographs
                    (c >= 0x3040 && c <= 0x30FF) ||
                    (c >= 0x0600 && c <= 0x06FF) ||
                    (c >= 0x0590 && c <= 0x05FF) ||
                    (c >= 0x0E00 && c <= 0x0E7F)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A pattern that matches the search String case sensitively but being lenient on whitespaces:
     * the pattern made from "a b c" should also match "a  b\nc".
     * If there is a whitespace at the beginning or the end we treat it as word boundary.
     */
    protected Pattern whitespaceLenientPattern(@Nonnull String searchString) {
        StringBuilder patternBuilder = new StringBuilder();
        if (searchString.matches("(?s)^\\s.*")) {
            patternBuilder.append("(?<=\\s|^|<)");
        }
        String[] words = searchString.split("\\s+");
        boolean first = true;
        for (String word : words) {
            if (word.isEmpty()) {
                continue;
            }
            if (!first) {
                patternBuilder.append("\\s+");
            }
            first = false;
            patternBuilder.append(Pattern.quote(word));
        }
        if (searchString.matches("(?s).*\\s$")) {
            patternBuilder.append("(?=\\s|$|>)");
        }
        return Pattern.compile(patternBuilder.toString());
    }

    /**
     * Handles replacement operations, supporting both JSON and form-based requests.
     *
     * @param request  the SlingHttpServletRequest, not null
     * @param response the SlingHttpServletResponse, not null
     * @throws IOException if an I/O error occurs
     */
    private void handleReplace(@Nonnull SlingHttpServletRequest request, @Nonnull SlingHttpServletResponse response)
            throws IOException {
        if (request.getContentType() != null && request.getContentType().contains("application/json")) {
            ReplaceRequest replaceRequest = null;
            try (Reader reader = request.getReader()) {
                replaceRequest = objectMapper.readValue(reader, ReplaceRequest.class);
                if (replaceRequest.page == null || replaceRequest.term == null ||
                        replaceRequest.replacement == null || replaceRequest.targets == null ||
                        replaceRequest.targets.isEmpty()) {
                    response.sendError(HttpServletResponse.SC_BAD_REQUEST);
                    response.getWriter().println("Required fields: page, term, replacement, targets");
                    return;
                }

                ResourceResolver resolver = request.getResourceResolver();
                // Use PageManager to retrieve the page and work on its content resource
                PageManager pageManager = resolver.adaptTo(PageManager.class);
                if (pageManager == null) {
                    response.sendError(SlingHttpServletResponse.SC_INTERNAL_SERVER_ERROR, "PageManager not available");
                    return;
                }
                Page page = pageManager.getPage(replaceRequest.page);
                if (page == null) {
                    response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST, "Page not found: " + replaceRequest.page);
                    return;
                }
                Resource pageContentResource = page.getContentResource();
                if (pageContentResource == null) {
                    response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST, "Content resource not found for page: " + replaceRequest.page);
                    return;
                }

                if (replaceRequest.createVersion) {
                    LOG.info("Creating version for page: {}", replaceRequest.page);
                    createVersion(pageContentResource, replaceRequest.term, replaceRequest.replacement);
                }

                Pattern replacePattern = whitespaceLenientPattern(replaceRequest.term);

                List<Changed> changedList = new ArrayList<>();
                List<Changed> skippedTargets = new ArrayList<>();  // Changed to List<Changed> to capture details
                boolean pageModified = false;
                // publishability has to be checked before changing a page - otherwise it's always false.
                boolean autoPublishable = replaceRequest.autoPublish && isAutoPublishable(pageContentResource);

                for (Target target : replaceRequest.targets) {
                    Resource componentResource = JcrConstants.JCR_CONTENT.equals(target.componentPath) ? pageContentResource :
                            pageContentResource.getChild(target.componentPath);
                    if (componentResource == null) {
                        LOG.warn("Component not found (may have been deleted): {} in page {}",
                                target.componentPath, replaceRequest.page);
                        // Create a Changed object for skipped item to preserve details
                        Changed skipped = new Changed();
                        skipped.componentPath = target.componentPath;
                        skipped.property = target.property;
                        skipped.excerpt = "";
                        skipped.oldValue = "";
                        skipped.newValue = null;
                        skippedTargets.add(skipped);
                        continue; // Skip instead of failing
                    }

                    // Capture the original value
                    ValueMap props = componentResource.adaptTo(ValueMap.class);
                    String oldVal = props != null ? props.get(target.property, String.class) : null;

                    // Check if content still matches the search pattern
                    if (oldVal == null || !replacePattern.matcher(oldVal).find()) {
                        // Content has changed since search - skip this property
                        LOG.info("Content already modified or doesn't match search pattern: {} in {} of page {}",
                                target.property, target.componentPath, replaceRequest.page);
                        // Create a Changed object for skipped item with details
                        Changed skipped = new Changed();
                        skipped.componentPath = target.componentPath;
                        skipped.property = target.property;
                        skipped.excerpt = oldVal != null ? createExcerpt(oldVal, replacePattern, SURROUNDING_CHARS) : "";
                        skipped.oldValue = oldVal != null ? oldVal : "";
                        skipped.newValue = null;
                        skippedTargets.add(skipped);
                        continue; // Skip but continue with other properties
                    }

                    // Validate occurrence count matches what was found during search
                    // Only validate if expectedOccurrences was actually set (>= 0 means it was set during search)
                    if (target.expectedOccurrences >= 0) {
                        int currentOccurrences = countMatches(oldVal, replacePattern);
                        if (currentOccurrences != target.expectedOccurrences) {
                            LOG.info("Occurrence count mismatch (expected {}, found {}) for property {} in {} of page {}",
                                    target.expectedOccurrences, currentOccurrences,
                                    target.property, target.componentPath, replaceRequest.page);
                            // Create a Changed object for skipped item with details
                            Changed skipped = new Changed();
                            skipped.componentPath = target.componentPath;
                            skipped.property = target.property;
                            skipped.excerpt = createExcerpt(oldVal, replacePattern, SURROUNDING_CHARS);
                            skipped.oldValue = oldVal;
                            skipped.newValue = null;
                            skippedTargets.add(skipped);
                            continue; // Skip due to occurrence count mismatch
                        }
                    }

                    // Replace and capture new value.
                    String newVal = replaceInProperty(componentResource, target.property, replacePattern, replaceRequest.replacement);
                    if (newVal != null) {
                        Changed ch = new Changed();
                        ch.componentPath = target.componentPath;
                        ch.property = target.property;
                        ch.excerpt = createExcerpt(newVal,
                                Pattern.compile(Pattern.quote(replaceRequest.replacement)),
                                SURROUNDING_CHARS);
                        ch.oldValue = oldVal;
                        ch.newValue = newVal;
                        changedList.add(ch);
                        pageModified = true;
                    } else {
                        // No changes made - likely because the content format is different
                        LOG.warn("Could not replace in property: {} in {} of page {}",
                                target.property, target.componentPath, replaceRequest.page);
                        // Create a Changed object for skipped item with details
                        Changed skipped = new Changed();
                        skipped.componentPath = target.componentPath;
                        skipped.property = target.property;
                        skipped.excerpt = createExcerpt(oldVal, replacePattern, SURROUNDING_CHARS);
                        skipped.oldValue = oldVal;
                        skipped.newValue = null;
                        skippedTargets.add(skipped);
                    }
                }

                Boolean published = null;
                if (pageModified) {
                    pageManager.touch(page.adaptTo(Node.class), true, Calendar.getInstance(), false);
                    resolver.commit();
                    if (replaceRequest.autoPublish) {
                        if (autoPublishable) {
                            LOG.info("Auto‑publishing page: {}", replaceRequest.page);
                            publishPage(pageContentResource);
                            published = true;
                        } else {
                            published = false;
                        }
                    }
                }

                response.setStatus(SlingHttpServletResponse.SC_OK);
                response.setContentType("application/json");
                ReplacePageResponse pageResp = new ReplacePageResponse();
                pageResp.page = replaceRequest.page;
                pageResp.changed = changedList;
                pageResp.skipped = skippedTargets;
                pageResp.published = published;
                response.getWriter().write(objectMapper.writeValueAsString(pageResp));
            } catch (JsonProcessingException e) {
                response.sendError(SlingHttpServletResponse.SC_BAD_REQUEST, "Malformed JSON request");
            } catch (WCMException e) {
                LOG.error("{} on {}", e, replaceRequest, e);
                throw new IOException("Error during replace operation", e);
            }
        } else {
            throw new IOException("Unsupported content type: " + request.getContentType());
        }
    }

    /**
     * Replaces occurrences of the specified term with the replacement in the resource property.
     * Returns the new property value if changed; otherwise returns null.
     *
     * @param resource     the resource to modify, not null
     * @param propertyName the name of the property, not null
     * @param termPattern  a pattern for the search term, not null
     * @param replacement  the replacement string, not null
     * @return the new property value if a change was made; null otherwise
     */
    private String replaceInProperty(@Nonnull Resource resource, @Nonnull String propertyName,
                                     @Nonnull Pattern termPattern, @Nonnull String replacement) {
        ValueMap properties = resource.adaptTo(ValueMap.class);
        if (properties == null || !properties.containsKey(propertyName)) {
            return null;
        }
        String value = properties.get(propertyName, String.class);
        if (value == null) {
            return null;
        }
        String newValue = termPattern.matcher(value).replaceAll(replacement);
        if (!newValue.equals(value)) {
            ModifiableValueMap modifiableProperties = resource.adaptTo(ModifiableValueMap.class);
            if (modifiableProperties == null) {
                LOG.warn("Cannot get ModifiableValueMap for resource: {}", resource.getPath());
                return null;
            }
            modifiableProperties.put(propertyName, newValue);

            // Also replace pattern in target language saved values for the property to make it consistent.
            // This is not entirely without doubt, though, but probably the best way.
            AITranslatePropertyWrapper wrapper = new AITranslatePropertyWrapper(null, modifiableProperties, propertyName);
            if (wrapper.getTranslatedCopy() != null) {
                wrapper.setTranslatedCopy(termPattern.matcher(wrapper.getTranslatedCopy()).replaceAll(replacement));
            }
            if (wrapper.getNewTranslatedCopy() != null) {
                wrapper.setNewTranslatedCopy(termPattern.matcher(wrapper.getNewTranslatedCopy()).replaceAll(replacement));
            }
            if (wrapper.getAcceptedTranslation() != null) {
                wrapper.setAcceptedTranslation(termPattern.matcher(wrapper.getAcceptedTranslation()).replaceAll(replacement));
            }

            return newValue;
        }
        return null;
    }

    /**
     * Sends a Server-Sent Event to the client.
     *
     * @param response  the SlingHttpServletResponse, not null
     * @param eventName the event name, not null
     * @param data      the event data as a JSON string, not null
     * @throws IOException if an I/O error occurs while sending the event
     */
    private void sendEvent(@Nonnull SlingHttpServletResponse response, @Nonnull String eventName,
                           @Nonnull String data) throws IOException {
        response.getWriter().write("event: " + eventName + "\n");
        response.getWriter().write("data: " + data + "\n\n");
        response.getWriter().flush();
    }

    /**
     * Creates a revision of the page using the PageManager's createRevision method.
     *
     * @param pageResource the page resource to version, not null
     * @param term         the search term used, not null
     * @param replacement  the replacement text, not null
     * @throws IOException if version creation fails
     */
    private void createVersion(@Nonnull Resource pageResource, @Nonnull String term, @Nonnull String replacement)
            throws IOException {
        try {
            PageManager pageManager = Objects.requireNonNull(pageResource.getResourceResolver().adaptTo(PageManager.class));
            Page page = pageManager.getContainingPage(pageResource.getPath());
            pageManager.createRevision(page, null, "Before replacing '" + term + "' with '" + replacement + "'");
        } catch (Exception e) {
            LOG.error("Error creating version for page: {}", pageResource.getPath(), e);
            throw new IOException("Failed to create revision", e);
        }
    }

    /**
     * New method to determine if the page qualifies for auto‑publication.
     *
     * @param contentResource the page resource to check, not null
     * @return true if the page qualifies for auto‑publication, false otherwise
     */
    private boolean isAutoPublishable(@Nonnull Resource contentResource) throws IOException {
        try {
            ValueMap vm = contentResource.getValueMap();
            Calendar lastModified = vm.get("cq:lastModified", Calendar.class);
            Calendar lastReplicated = vm.get("cq:lastReplicated", Calendar.class);
            String lastAction = vm.get("cq:lastReplicationAction", String.class);
            return lastModified != null && lastReplicated != null
                    && !lastModified.after(lastReplicated)
                    && "Activate".equals(lastAction);
        } catch (Exception e) {
            LOG.error("Error checking auto‑publish eligibility for page: {}", contentResource.getPath(), e);
            throw new IOException("Failed to check auto‑publish eligibility", e);
        }
    }

    /**
     * New method to publish the page.
     *
     * @param contentResource the page resource to publish, not null
     * @throws IOException if publishing fails
     */
    private void publishPage(@Nonnull Resource contentResource) throws IOException {
        try {
            Session session = Objects.requireNonNull(contentResource.getResourceResolver().adaptTo(Session.class));
            replicator.replicate(session, ReplicationActionType.ACTIVATE, contentResource.getPath());
        } catch (Exception e) {
            LOG.error("Error publishing page: {}", contentResource.getPath(), e);
            throw new IOException("Failed to auto‑publish page", e);
        }
    }

    // --- Static inner classes for various objects ---

    protected static class SearchParams {
        public String rootPath;
        public String multiRoot;
        public String term;
        public Boolean allProps;
    }

    protected static class SearchPageResponse {
        public String page;
        public List<Match> matches;
    }

    protected static class SummaryResponse {
        public int pages;
        public int matches;
    }

    protected static class ReplacePageResponse {
        public String page;
        public List<Changed> changed;
        public List<Changed> skipped;
        public Boolean published;
    }

    protected static class Match {
        public String componentPath;
        public String property;
        public String excerpt;
        public int occurrenceCount; // Number of matches found in this property
    }

    protected static class Changed {
        public String componentPath;
        public String property;
        public String excerpt;
        public String oldValue;
        public String newValue;
    }

    protected static class ReplaceRequest {
        public String page;
        public String term;
        public String replacement;
        public List<Target> targets;
        public boolean createVersion;
        public boolean autoPublish;

        @Override
        public String toString() {
            return "ReplaceRequest{" +
                    "page='" + page + '\'' +
                    ", term='" + term + '\'' +
                    ", replacement='" + replacement + '\'' +
                    ", createVersion=" + createVersion +
                    ", autoPublish=" + autoPublish +
                    '}';
        }
    }

    protected static class Target {
        public String componentPath;
        public String property;
        public int expectedOccurrences = -1; // Expected number of occurrences from search phase (-1 means not set)
    }

}
