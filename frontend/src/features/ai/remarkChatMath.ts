import type {Extension as MarkdownExtension} from 'mdast-util-from-markdown';
import type {Code, Construct, Extension, State} from 'micromark-util-types';

declare module 'micromark-util-types' {
  interface TokenTypeMap {
    chatMath: 'chatMath';
    chatMathData: 'chatMathData';
    chatMathLineEnding: 'chatMathLineEnding';
  }
}

const dollar = 36;
const backslash = 92;
const whitespace = (code: Code) => code === null || code < 0 || code === 32;
const digit = (code: Code) => code !== null && code >= 48 && code <= 57;
const priceInProse = /^\$\d[\d.,]*(?:[，。；：、！？]|\s+\p{L}{2,}\b)/u;

// Register at the inline tokenizer so Markdown escapes, links and code spans
// retain their own parsing rules and TeX contents are never parsed as Markdown.
const math: Construct = {
  tokenize(effects, ok, nok) {
    const {sliceSerialize} = this;
    let display = false;
    let close: number = dollar;
    let previous: Code = null;
    let hasContent = false;
    let inData = true;

    return start;

    function start(code: Code): State {
      effects.enter('chatMath');
      effects.enter('chatMathData');
      effects.consume(code);
      return code === dollar ? dollarOpen : slashOpen;
    }

    function dollarOpen(code: Code) {
      if (code === dollar) {
        display = true;
        effects.consume(code);
        return body;
      }
      return whitespace(code) ? nok(code) : body(code);
    }

    function slashOpen(code: Code) {
      if (code !== 40 && code !== 91) return nok(code);
      display = code === 91;
      close = code + (display ? 2 : 1);
      effects.consume(code);
      return body;
    }

    function body(code: Code): ReturnType<State> {
      if (code === null || (!display && (code < -2 || code === 96))) return nok(code);
      if (code < -2) {
        if (inData) effects.exit('chatMathData');
        effects.enter('chatMathLineEnding');
        effects.consume(code);
        effects.exit('chatMathLineEnding');
        inData = false;
        return body;
      }
      if (!inData) {
        effects.enter('chatMathData');
        inData = true;
      }
      if (code === backslash) {
        effects.consume(code);
        return escaped;
      }
      if (code === dollar && close === dollar) {
        if (!hasContent || (!display && whitespace(previous))) return nok(code);
        effects.consume(code);
        return display ? secondDollar : afterDollar;
      }
      return consume(code);
    }

    function consume(code: Code) {
      if (!whitespace(code)) hasContent = true;
      previous = code;
      effects.consume(code);
      return body;
    }

    function escaped(code: Code) {
      if (code === null || code < -2) return body(code);
      if (code === close && close !== dollar && hasContent) {
        effects.consume(code);
        return done;
      }
      return consume(code);
    }

    function secondDollar(code: Code) {
      if (code !== dollar) return body(code);
      effects.consume(code);
      return done;
    }

    function afterDollar(code: Code) {
      // E.g. "$5 and $10" is prose with prices.
      return digit(code) || code === dollar ? nok(code) : done(code);
    }

    function done(code: Code) {
      effects.exit('chatMathData');
      const token = effects.exit('chatMath');
      if (!display && close === dollar && priceInProse.test(sliceSerialize(token))) return nok(code);
      return ok(code);
    }
  },
};

const syntax: Extension = {text: {[dollar]: math, [backslash]: math}};
const fromMarkdown: MarkdownExtension = {
  enter: {
    chatMath(token) {
      const source = this.sliceSerialize(token);
      const display = source.startsWith('$$') || source.startsWith('\\[');
      const delimiter = source.startsWith('$') && !display ? 1 : 2;
      this.enter({
        type: 'inlineCode',
        value: source,
        data: {
          hName: 'span',
          hProperties: {
            'data-chat-math': display ? 'display' : 'inline',
            'data-latex': source.slice(delimiter, -delimiter).trim(),
          },
          hChildren: [{type: 'text', value: source}],
        },
      }, token);
    },
  },
  exit: {
    chatMath(token) {
      this.exit(token);
    },
  },
};

export default function remarkChatMath(this: { data(): object }) {
  const data = this.data() as { micromarkExtensions?: Extension[]; fromMarkdownExtensions?: MarkdownExtension[] };
  (data.micromarkExtensions ??= []).push(syntax);
  (data.fromMarkdownExtensions ??= []).push(fromMarkdown);
}
