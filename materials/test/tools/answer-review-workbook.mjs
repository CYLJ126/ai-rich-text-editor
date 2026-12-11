import fs from 'node:fs/promises';
import path from 'node:path';
import {FileBlob, SpreadsheetFile, Workbook} from '@oai/artifact-tool';

const [action, source, target, previews] = process.argv.slice(2);
const reviewSheet = '逐题评审';
const evidenceSheet = '入模证据';

function rowHeight(text, width) {
    const limit = Math.max(1, (width - 16) / 14);
    return String(text ?? '').split('\n').reduce((total, line) => {
        const units = Array.from(line).reduce((sum, char) => sum + (char.codePointAt(0) > 127 ? 1 : 0.55), 0);
        return total + Math.max(1, Math.ceil(units / limit));
    }, 0);
}

function writeSheet(workbook, name, rows, widths, tableName) {
    const sheet = workbook.worksheets.add(name);
    sheet.showGridLines = false;
    const populated = sheet.getRangeByIndexes(0, 0, rows.length, widths.length);
    populated.values = rows;
    const table = sheet.tables.add(populated.address.split('!').at(-1), true, tableName);
    table.style = 'TableStyleLight1';
    table.showBandedRows = false;
    table.showFilterButton = true;
    populated.format.font = {name: 'Helvetica Neue', size: 10, color: '#182637'};
    populated.format.verticalAlignment = 'top';
    populated.format.wrapText = true;
    const headers = sheet.getRangeByIndexes(0, 0, 1, widths.length);
    headers.format.fill = '#233750';
    headers.format.font = {name: 'Helvetica Neue', size: 10, bold: true, color: '#FFFFFF'};
    headers.format.horizontalAlignment = 'center';
    headers.format.verticalAlignment = 'center';
    headers.format.rowHeightPx = 30;
    headers.format.borders = {insideVertical: {style: 'thin', color: '#F1F5F9'}};
    widths.forEach((width, column) => {
        sheet.getRangeByIndexes(0, column, rows.length, 1).format.columnWidthPx = width;
    });
    for (let index = 1; index < rows.length; index += 1) {
        const row = sheet.getRangeByIndexes(index, 0, 1, widths.length);
        row.format.rowHeightPx = Math.min(520, Math.max(36, 14 + 18 * Math.max(...rows[index].map((text, col) => rowHeight(text, widths[col])))));
        if (index % 2 === 0) row.format.fill = '#F5F8FC';
    }
    sheet.freezePanes.freezeRows(1);
    return sheet;
}

if (action === 'export') {
    const payload = JSON.parse(await fs.readFile(source, 'utf8'));
    const workbook = Workbook.create();
    const reviewWidths = [104, 62, 276, 290, 390, 102, 105, 62, ...Array(payload.maxPoints).fill(66), 335, 270];
    const review = writeSheet(workbook, reviewSheet, payload.reviews, reviewWidths, 'AnswerReviewTable');
    const count = payload.reviews.length - 1;
    const editable = review.getRangeByIndexes(1, 5, count, payload.maxPoints + 4);
    editable.format.fill = '#FFF4CD';
    editable.setNumberFormat('@');
    review.getRangeByIndexes(1, 6, count, 1).dataValidation = {rule: {type: 'list', values: ['待评审', '已评审']}};
    review.getRangeByIndexes(1, 7, count, 1 + payload.maxPoints).dataValidation = {
        rule: {
            type: 'list',
            values: ['是', '否']
        }
    };
    writeSheet(workbook, evidenceSheet, payload.evidence, [104, 64, 130, 232, 74, 560, 248, 270], 'ModelEvidenceTable');
    workbook.recalculate();
    if (previews) {
        await fs.mkdir(previews, {recursive: true});
        for (const [name, range, output] of [[reviewSheet, 'A1:E4', 'reviews.png'], [reviewSheet, 'F1:N4', 'inputs.png'], [evidenceSheet, 'A1:F4', 'evidence.png']]) {
            const image = await workbook.render({sheetName: name, range, scale: 1, format: 'png'});
            await fs.writeFile(path.join(previews, output), new Uint8Array(await image.arrayBuffer()));
        }
    }
    const output = await SpreadsheetFile.exportXlsx(workbook);
    await output.save(target);
} else if (action === 'import') {
    const workbook = await SpreadsheetFile.importXlsx(await FileBlob.load(source));
    const rows = workbook.worksheets.getItem(reviewSheet).getUsedRange(true).values;
    await fs.writeFile(target, JSON.stringify(rows));
} else {
    throw new Error('Specify export or import');
}
