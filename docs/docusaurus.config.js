// @ts-check
// `@type` JSDoc annotations allow editor autocompletion and type checking
// (when paired with `@ts-check`).
// There are various equivalent ways to declare your Docusaurus config.
// See: https://docusaurus.io/docs/api/docusaurus-config

import { themes as prismThemes } from 'prism-react-renderer';

const LLMS_GUIDANCE = [
    '- Start with Get Started, AI Services, Tools and Chat Memory. Each integration page covers one provider or store.',
    '- Java 17 or newer. Group ID `dev.langchain4j`; `langchain4j-bom` keeps module versions in line. The latest release is on the Get Started page.',
    '- https://docs.langchain4j.dev/ describes the latest release. https://docs.langchain4j.dev/next/ is built from the main branch and can describe features that are not released yet.',
    '- Since 1.0: `ChatModel` / `StreamingChatModel` (formerly `ChatLanguageModel` / `StreamingChatLanguageModel`), called with `chat(...)` (formerly `generate(...)`); AI Services take them with `.chatModel(...)` / `.streamingChatModel(...)`. Code written for 0.x does not compile with 1.x.',
    '- Javadoc: https://docs.langchain4j.dev/apidocs/index.html',
];

/** @type {import('@docusaurus/types').Config} */
const config = {
    title: 'LangChain4j',
    tagline: 'Build LLM-powered Java applications and agents',
    favicon: 'img/favicon.ico',

    onBrokenLinks: 'throw',
    onBrokenAnchors: 'throw',
    onBrokenMarkdownLinks: 'warn', // ideally this should have a stricter value set - 'throw'
    onDuplicateRoutes: 'warn', // ideally this should have a stricter value set - 'throw'

    // Set the production url of your site here
    url: 'https://docs.langchain4j.dev',
    // Set the /<baseUrl>/ pathname under which your site is served
    // For GitHub pages deployment, it is often '/<projectName>/'
    baseUrl: '/',
    // GitHub Pages serves every page from a folder and redirects /intro to /intro/.
    // With a trailing slash, links, canonical URLs and the sitemap point to the served URL, not to a redirect.
    trailingSlash: true,

    // GitHub pages deployment config.
    // If you aren't using GitHub pages, you don't need these.
    organizationName: 'LangChain4j', // Usually your GitHub org/user name.
    projectName: 'LangChain4j', // Usually your repo name.

    // Even if you don't use internationalization, you can use this field to set
    // useful metadata like html lang. For example, if your site is Chinese, you
    // may want to replace "en" with "zh-Hans".
    i18n: {
        defaultLocale: 'en',
        locales: ['en'],
    },

    presets: [
        [
            'classic',
            /** @type {import('@docusaurus/preset-classic').Options} */
            ({
                docs: {
                    path: '.generated/next',
                    routeBasePath: '', // change this to any URL route you'd want. For example: `home` - if you want /home/intro.
                    sidebarPath: './sidebars.js',
                    // Please change this to your repo.
                    // Remove this to remove the "edit this page" links.
                    versions: {
                        current: {
                            label: 'Next (unreleased)',
                            noIndex: true,
                        },
                    },
                    editUrl: ({version, versionDocsDirPath, docPath}) =>
                        version === 'current'
                            ? `https://github.com/langchain4j/langchain4j/blob/main/docs/docs/${docPath}`
                            : `https://github.com/langchain4j/langchain4j/blob/main/docs/${versionDocsDirPath}/${docPath}`,
                },
                blog: {
                    blogTitle: 'LangChain4j Blog',
                    blogDescription: 'Release highlights and articles about building LLM-powered Java applications and agents with LangChain4j',
                    showReadingTime: true,
                    editUrl:
                        'https://github.com/langchain4j/langchain4j/blob/main/docs',
                    feedOptions: {
                        type: ['rss', 'atom'],
                        title: 'LangChain4j Blog',
                        description: 'Release highlights and articles about LangChain4j',
                        copyright: `Copyright © ${new Date().getFullYear()} LangChain4j`,
                    },
                    onInlineAuthors: 'throw',
                    onInlineTags: 'throw',
                    onUntruncatedBlogPosts: 'throw',
                },
                theme: {
                    customCss: './src/css/custom.css',
                },
                gtag: {
                    trackingID: 'G-ZK8CM68FC9',
                    anonymizeIP: true,
                },
            }),
        ],
    ],

    themeConfig:
        /** @type {import('@docusaurus/preset-classic').ThemeConfig} */
        ({
            image: 'img/langchain4j-social-card.png',
            docs: {
                sidebar: {
                    hideable: true
                }
            },
            navbar: {
                title: 'LangChain4j',
                logo: {
                    alt: 'LangChain4j Logo',
                    src: 'img/langchain4j-logo-256.png',
                },
                items: [
                    {
                        type: 'docsVersionDropdown',
                        position: 'right',
                    },
                    {
                        type: 'docSidebar',
                        sidebarId: 'tutorialSidebar',
                        position: 'left',
                        label: 'Introduction',
                    },
                    { to: '/get-started', label: 'Get Started', position: 'left' },
                    { to: '/category/tutorials', label: 'Tutorials', position: 'left' },
                    { to: '/category/integrations', label: 'Integrations', position: 'left' },
                    {
                        label: 'Resources',
                        position: 'left',
                        items: [
                            { to: '/useful-materials', label: 'Useful Materials' },
                            {
                                href: 'https://github.com/langchain4j/langchain4j-examples',
                                label: 'Examples',
                            },
                            {
                                href: 'https://docs.langchain4j.dev/apidocs/index.html',
                                label: 'Javadoc',
                            },
                        ],
                    },
                    { to: '/blog', label: 'Blog', position: 'left' },
                    {
                        href: 'https://chat.langchain4j.dev/',
                        label: 'Ask AI',
                        position: 'left',
                    },
                    {
                        href: 'https://github.com/langchain4j/langchain4j',
                        label: 'GitHub',
                        position: 'right',
                    },
                    {
                        label: 'Community',
                        position: 'right',
                        items: [
                            {
                                href: 'https://x.com/langchain4j',
                                label: 'X',
                            },
                            {
                                href: 'https://bsky.app/profile/langchain4j.dev',
                                label: 'Bluesky',
                            },
                            {
                                href: 'https://discord.com/invite/JzTFvyjG6R',
                                label: 'Discord',
                            },
                        ],
                    },
                ],
            },
            footer: {
                style: 'dark',
                links: [
                    {
                        title: 'Docs',
                        items: [
                            {
                                label: 'Introduction',
                                to: '/intro',
                            },
                            {
                                label: 'Get Started',
                                to: '/get-started',
                            },
                            {
                                label: 'Tutorials',
                                to: '/category/tutorials',
                            },
                            {
                                label: 'Integrations',
                                to: '/category/integrations',
                            },
                            {
                                label: 'Useful Materials',
                                to: '/useful-materials',
                            },
                            {
                                label: 'Examples',
                                href: 'https://github.com/langchain4j/langchain4j-examples',
                            },
                            {
                                label: 'Ask AI (experimental)',
                                href: 'https://chat.langchain4j.dev/',
                            },
                            {
                                label: 'Javadoc',
                                href: 'https://docs.langchain4j.dev/apidocs/index.html',
                            },
                            {
                                label: 'llms.txt (for coding agents)',
                                href: 'https://docs.langchain4j.dev/llms.txt',
                            },
                        ],
                    },
                    {
                        title: 'Community',
                        items: [
                            {
                                label: 'GitHub',
                                href: 'https://github.com/langchain4j/langchain4j',
                            },
                            {
                                label: 'X',
                                href: 'https://x.com/langchain4j',
                            },
                            {
                                label: 'Bluesky',
                                href: 'https://bsky.app/profile/langchain4j.dev',
                            },
                            {
                                label: 'Discord',
                                href: 'https://discord.com/invite/JzTFvyjG6R',
                            },
                            {
                                label: 'Stack Overflow',
                                href: 'https://stackoverflow.com/questions/tagged/langchain4j',
                            },
                        ],
                    },
                ],
                copyright: `LangChain4j Documentation ${new Date().getFullYear()}. Built with Docusaurus.`,
            },
            prism: {
                theme: prismThemes.github,
                darkTheme: prismThemes.dracula,
                additionalLanguages: ['java'],
            },
        }),
    markdown: {
        mermaid: true,
    },
    themes: ['@docusaurus/theme-mermaid'],
    plugins: [
        [
            require.resolve("docusaurus-lunr-search"),
            {
                // The index is loaded on every page view; the unreleased docs at /next/ would make it about 75% larger.
                excludeRoutes: ['/next/**'],
            },
        ],
        [
            'docusaurus-plugin-llms',
            {
                title: 'LangChain4j',
                description: 'LangChain4j is an open-source Java library for building LLM-powered applications and agents on the JVM. '
                    + 'It offers a unified API over LLM providers and embedding (vector) stores, AI Services, tools (function calling), '
                    + 'MCP, RAG, agents, guardrails and structured outputs, and works with plain Java, Quarkus, Spring Boot, Helidon and Micronaut.',
                rootContent: [
                    'Each link points to a Markdown copy of one page. Fetch only the pages you need; llms-full.txt has all pages in one large file.',
                    '',
                    ...LLMS_GUIDANCE,
                ].join('\n'),
                fullRootContent: [
                    'This file contains all documentation pages in one document. llms.txt lists the pages, each with a link to its Markdown copy.',
                    '',
                    ...LLMS_GUIDANCE,
                ].join('\n'),
                docsDir: '.generated/next',
                versions: 'auto',
                generateMarkdownFiles: true,
                excludeImports: true,
                removeDuplicateHeadings: true,
                includeOrder: [
                    'intro.md',
                    'get-started.md',
                    'tutorials/chat-and-language-models.md',
                    'tutorials/chat-memory.md',
                    'tutorials/ai-services.md',
                    'tutorials/tools.md',
                    'tutorials/structured-outputs.md',
                    'tutorials/rag.md',
                    'tutorials/mcp.md',
                    'tutorials/**',
                    'integrations/**',
                ],
            },
        ],
    ]
};

export default config;
