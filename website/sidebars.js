/** @type {import('@docusaurus/plugin-content-docs').SidebarsConfig} */
export default {
  docs: [
    'index',
    {type: 'category', label: 'Get started', collapsed: false, items: [
      'get-started/run-the-example', 'get-started/add-to-your-project', 'get-started/first-agent', 'get-started/first-workflow',
      'get-started/spring-boot', 'get-started/already-using-pekko']},
    {type: 'category', label: 'Concepts', collapsed: false, items: [
      'concepts/how-it-works', 'concepts/agents-and-sessions', 'concepts/workflows', 'concepts/participants',
      'concepts/durability', 'concepts/replay', 'concepts/personal-data', 'concepts/why-kin']},
    {type: 'category', label: 'Guides', collapsed: false, items: [
      'guides/tools-and-approvals', 'guides/model-providers', 'guides/budgets-and-memory', 'guides/agents-calling-agents',
      'guides/skills-profiles-hooks', 'guides/people-and-tasks', 'guides/plan-nodes', 'guides/triggers-and-events',
      'guides/robots', 'guides/robot-clients', 'guides/vda5050', 'guides/mcp', 'guides/grpc', 'guides/testing']},
    {type: 'category', label: 'Operate', collapsed: false, items: [
      'operate/postgres', 'operate/clustering', 'operate/dev-viewer', 'operate/governance', 'operate/console', 'operate/console-mcp',
      'operate/edit-workflows', 'operate/observability']},
    {type: 'category', label: 'Reference', collapsed: false, items: [
      'reference/modules', 'reference/configuration', 'reference/graph-spec', 'reference/failure-kinds', 'reference/limits',
      {type: 'link', label: 'Java API', href: 'pathname:///api/index.html'}]},
    'contributing',
  ],
};
