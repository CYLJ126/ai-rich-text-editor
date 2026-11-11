import {copyFile} from 'node:fs/promises';

const canonical = new URL('../../backend/arte-article/src/main/resources/com/arte/article/contract/article-schema-v1.json', import.meta.url);
const frontend = new URL('../src/services/arte-article/article-schema-v1.json', import.meta.url);

await copyFile(canonical, frontend);
