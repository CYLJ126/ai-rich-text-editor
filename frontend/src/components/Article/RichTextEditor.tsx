import {ArticleWritingEditor, type ArticleWritingEditorProps} from './ArticleWritingEditor';

export interface RichTextEditorProps {
  writing: ArticleWritingEditorProps;
}

export default function RichTextEditor({writing}: RichTextEditorProps) {
  return <ArticleWritingEditor {...writing} classicLayout/>;
}
