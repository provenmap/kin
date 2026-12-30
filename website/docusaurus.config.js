import path from 'node:path';
import {themes} from 'prism-react-renderer';
import snippets from './plugins/snippets.js';

// The address comes from the environment, so the same source builds locally and for GitHub Pages.
// DOCS_REPO is "owner/name"; without it the GitHub and "Edit this page" links are left out.
const url = process.env.DOCS_URL || 'http://localhost:3000';
const baseUrl = process.env.DOCS_BASE_URL || '/';
const repo = process.env.DOCS_REPO ? `https://github.com/${process.env.DOCS_REPO}` : null;

/** @type {import('@docusaurus/types').Config} */
export default {
  title: 'Durable Agents',
  tagline: 'Durable LLM agents and workflows for Java, built on Apache Pekko',
  favicon: 'img/favicon.svg',
  url,
  baseUrl,
  onBrokenLinks: 'throw',
  onBrokenAnchors: 'throw',
  markdown: {mermaid: true, hooks: {onBrokenMarkdownLinks: 'throw', onBrokenMarkdownImages: 'throw'}},
  future: {v4: true, faster: true},
  presets: [
    [
      'classic',
      /** @type {import('@docusaurus/preset-classic').Options} */
      ({
        docs: {
          routeBasePath: '/',
          sidebarPath: './sidebars.js',
          editUrl: repo ? `${repo}/edit/main/website/` : undefined,
          beforeDefaultRemarkPlugins: [[snippets, {root: path.resolve('snippets')}]],
          versions: {current: {label: '0.1 (unreleased)'}},
        },
        blog: false,
        theme: {customCss: './src/css/custom.css'},
      }),
    ],
  ],
  themes: [
    '@docusaurus/theme-mermaid',
    [
      '@easyops-cn/docusaurus-search-local',
      {hashed: true, indexBlog: false, docsRouteBasePath: '/', highlightSearchTermsOnTargetPage: true},
    ],
  ],
  themeConfig:
    /** @type {import('@docusaurus/preset-classic').ThemeConfig} */
    ({
      image: 'img/social-card.png', // made from social-card.html
      colorMode: {respectPrefersColorScheme: true},
      navbar: {
        title: 'Durable Agents',
        logo: {alt: '', src: 'img/favicon.svg'},
        items: [
          {type: 'docSidebar', sidebarId: 'docs', label: 'Docs', position: 'left'},
          {href: 'pathname:///api/index.html', label: 'Java API', position: 'left'},
          ...(repo ? [{href: repo, label: 'GitHub', position: 'right'}] : []),
        ],
      },
      docs: {sidebar: {hideable: true}},
      footer: {
        copyright:
          'Durable Agents is licensed under Apache 2.0. Apache Pekko, Pekko and Apache are trademarks of the Apache Software Foundation, which does not endorse this project.',
      },
      prism: {
        theme: themes.github,
        darkTheme: themes.dracula,
        additionalLanguages: ['java', 'kotlin', 'bash', 'json', 'protobuf', 'yaml', 'properties'],
      },
      // One theme for both modes, coloured in custom.css. With two, a dark page's first load can keep the light drawing.
      mermaid: {theme: {light: 'neutral', dark: 'neutral'}},
    }),
};
