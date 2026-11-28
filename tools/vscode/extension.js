// Lullaby for VS Code: a docs link on every word that has a page (Lullaby's names, Lua's keywords and built-ins,
// which go to the docs' "Lua basics" page), a link to the styled( ) page on tags inside strings, and color swatches
// for hex colors in tags (<#f00>, <shadow #ff000080>). The word list (vscode-index.json) is made by the docs build
// (tools/docs/Docs.java, vscodeIndex) and packed in with `gradlew vscode`. Plain JavaScript, no dependencies.
const vscode = require("vscode");
const index = require("./vscode-index.json");

const WORDS = index.words;
const link = (id, name) => `[Lullaby docs: ${name}](${index.site}#${encodeURIComponent(id)})`;

// The tag around the cursor in this line, if any: "<hover text 'x'>" (a styled( ) tag inside a string).
function tagAt(line, column) {
  const open = line.lastIndexOf("<", column);
  if (open < 0) return false;
  const close = line.indexOf(">", open);
  return close >= column && /^<\/?(#[0-9a-fA-F]{3,6}|[a-z_]+)(\s[^<>]*)?>$/.test(line.slice(open, close + 1));
}

function hover(doc, pos) {
  const range = doc.getWordRangeAtPosition(pos, /[A-Za-z_]\w*(?:\.[A-Za-z_]\w*)*/);
  if (!range) return tagAt(doc.lineAt(pos.line).text, pos.character) && WORDS.styled
    ? new vscode.Hover(new vscode.MarkdownString(link(...WORDS.styled))) : undefined;
  // a.b.c: the part under the cursor, first with what is before it ("string.format", "java.class"), then alone
  const text = doc.getText(range);
  const parts = text.split(".");
  let at = pos.character - range.start.character, k = 0;
  for (let used = 0; k < parts.length - 1 && used + parts[k].length < at; k++) used += parts[k].length + 1;
  const found = WORDS[parts.slice(0, k + 1).join(".")] || WORDS[parts[k]];
  const lines = [];
  if (tagAt(doc.lineAt(pos.line).text, pos.character) && WORDS.styled) lines.push(link(...WORDS.styled));
  if (found && !(WORDS.styled && found[0] === "styled" && lines.length)) lines.push(link(...found));
  return lines.length ? new vscode.Hover(new vscode.MarkdownString(lines.join("  \n"))) : undefined;
}

// Hex colors in tags: <#f00>, <#ff0000>, <shadow #rrggbb> and <shadow #rrggbbaa>.
const HEX = /<(?:shadow\s+)?#([0-9a-fA-F]{8}|[0-9a-fA-F]{6}|[0-9a-fA-F]{3})(?=>)/g;
function colors(doc) {
  const out = [];
  for (let i = 0; i < doc.lineCount; i++) {
    const line = doc.lineAt(i).text;
    for (const m of line.matchAll(HEX)) {
      let hex = m[1];
      if (hex.length === 3) hex = hex.replace(/./g, "$&$&");
      const n = (s) => parseInt(s, 16) / 255;
      const start = m.index + m[0].length - m[1].length - 1;
      out.push(new vscode.ColorInformation(new vscode.Range(i, start, i, start + m[1].length + 1),
        new vscode.Color(n(hex.slice(0, 2)), n(hex.slice(2, 4)), n(hex.slice(4, 6)), hex.length === 8 ? n(hex.slice(6, 8)) : 1)));
    }
  }
  return out;
}
function presentations(color, context) {
  const h = (v) => Math.round(v * 255).toString(16).padStart(2, "0");
  const old = context.document.getText(context.range);
  const long = old.length === 9; // #rrggbbaa: keep the alpha
  return [new vscode.ColorPresentation("#" + h(color.red) + h(color.green) + h(color.blue) + (long ? h(color.alpha) : ""))];
}

function activate(context) {
  context.subscriptions.push(
    vscode.languages.registerHoverProvider("lua", { provideHover: hover }),
    vscode.languages.registerColorProvider("lua", { provideDocumentColors: colors, provideColorPresentations: presentations }));
}

module.exports = { activate, deactivate() {} };
