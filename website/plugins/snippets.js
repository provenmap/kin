import fs from 'node:fs';
import path from 'node:path';

// Fills ```java file="src/test/java/guides/X.java#region"``` blocks from website/snippets, which Gradle compiles
// and tests. A missing file or region fails the build, so a page cannot show code that is gone.
const FILE = /\bfile="([^"#]+)(?:#([\w-]+))?"/;
const MARKER = /^\s*\/\/ docs:(start|end):([\w-]+)\s*$/;

function region(lines, name, where) {
  const at = (kind) => lines.findIndex((l) => l.match(MARKER)?.[1] === kind && l.match(MARKER)?.[2] === name);
  const start = at('start');
  const end = at('end');
  if (start < 0 || end < start) throw new Error(`${where}: no region "${name}"`);
  return lines.slice(start + 1, end);
}

function dedent(lines) {
  const indents = lines.filter((l) => l.trim()).map((l) => l.match(/^ */)[0].length);
  const cut = Math.min(...indents);
  return lines.map((l) => l.slice(cut));
}

export default function snippets({root}) {
  const walk = (node, page) => {
    if (node.type === 'code' && node.meta) {
      const m = node.meta.match(FILE);
      if (m) {
        const where = `${page}: snippet ${m[1]}`;
        const file = path.join(root, m[1]);
        if (!fs.existsSync(file)) throw new Error(`${where}: no such file`);
        let lines = fs.readFileSync(file, 'utf8').split('\n');
        if (m[2]) lines = region(lines, m[2], where);
        node.value = dedent(lines.filter((l) => !MARKER.test(l))).join('\n').trim();
      }
    }
    node.children?.forEach((c) => walk(c, page));
  };
  return (tree, file) => walk(tree, path.relative(process.cwd(), file.path));
}
