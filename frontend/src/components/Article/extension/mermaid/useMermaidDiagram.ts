import {articleRandomId} from '@/services/arte-article/browserCrypto';
import type {Node} from '@tiptap/pm/model';
import mermaid from 'mermaid';
import {useEffect, useState} from 'react';

export function getMermaidCode(node: Node): string {
  const parts: string[] = [];
  node.forEach(child => {
    parts.push(child.type.name === 'hardBreak' ? '\n' : child.text ?? '');
  });
  return parts.join('');
}

type MermaidDiagram = { svg: string; error?: never } | { error: string; svg?: never };

export function useMermaidDiagram(code: string): MermaidDiagram | undefined {
  const [result, setResult] = useState<{ code: string; diagram: MermaidDiagram }>();

  useEffect(() => {
    if (!code.trim()) return;

    let cancelled = false;

    async function render() {
      try {
        const {svg} = await mermaid.render(`m-${articleRandomId()}`, code);
        if (!cancelled) setResult({code, diagram: {svg}});
      } catch (error) {
        if (cancelled) return;
        const details = error as { message?: string; str?: string } | null | undefined;
        setResult({code, diagram: {error: details?.message ?? details?.str ?? 'Unknown mermaid render error'}});
      }
    }

    void render();
    return () => {
      cancelled = true;
    };
  }, [code]);

  return result?.code === code ? result.diagram : undefined;
}
