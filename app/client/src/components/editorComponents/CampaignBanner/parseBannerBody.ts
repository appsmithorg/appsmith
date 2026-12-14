export type BannerBodyNode =
  | { type: "text"; text: string }
  | { type: "bold"; text: string }
  | { type: "link"; text: string; url: string };

const SAFE_URL_PATTERN = /^https?:\/\//i;
const LINE_BREAKS_PATTERN = /[\r\n]+/g;
const TOKEN_PATTERN = /\*\*(.+?)\*\*|\[([^[\]]+)\]\(([^()\s]+)\)/g;

export const isSafeBannerUrl = (url?: string | null): boolean =>
  typeof url === "string" && SAFE_URL_PATTERN.test(url);

const pushText = (nodes: BannerBodyNode[], text: string) => {
  if (!text) return;

  const last = nodes[nodes.length - 1];

  if (last && last.type === "text") {
    last.text += text;
  } else {
    nodes.push({ type: "text", text });
  }
};

/**
 * Parses an untrusted banner body into plain data. Only `**bold**` and
 * `[label](url)` are recognised; everything else stays literal text.
 */
export const parseBannerBody = (body?: string | null): BannerBodyNode[] => {
  if (!body) return [];

  const source = body.replace(LINE_BREAKS_PATTERN, " ");
  const nodes: BannerBodyNode[] = [];
  let cursor = 0;

  for (const match of source.matchAll(TOKEN_PATTERN)) {
    const [fullMatch, boldText, linkLabel, linkUrl] = match;
    const start = match.index ?? 0;

    pushText(nodes, source.slice(cursor, start));
    cursor = start + fullMatch.length;

    if (boldText !== undefined) {
      nodes.push({ type: "bold", text: boldText });
    } else if (isSafeBannerUrl(linkUrl)) {
      nodes.push({ type: "link", text: linkLabel, url: linkUrl });
    } else {
      pushText(nodes, linkLabel);
    }
  }

  pushText(nodes, source.slice(cursor));

  return nodes;
};
