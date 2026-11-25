import fs from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { Workbook, SpreadsheetFile } from '@oai/artifact-tool';

const serverRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..');
const workbook = Workbook.create();
// This script creates a disposable example only. The user's authority workbook is read-only.
const output = path.join(serverRoot, 'work/generated/room-rules/跑得快创建房间规则表.template.xlsx');
const headers = ['规则分类','界面显示文字','控件类型','可选项显示文字','默认项','是否显示','是否可选','是否必选'];
const publicRows = [
  ['房间设置','局数','单选','8局｜10局｜16局','8局','是','是','是'],
  ['房间设置','人数','单选','2人｜3人｜4人','3人','是','是','是'],
  ['房间设置','支付','单选','房主付','房主付','是','是','是'],
  ['房间设置','通用选项','多选','语音｜防作弊｜超时解散','无','是','是','否'],
];
const templateRows = [
  ['地区规则','首出要求','单选','必须黑桃3先出｜任意牌先出','必须黑桃3先出','是','是','是'],
  ['房间设置','人数','单选','2人｜3人','3人','是','是','是'],
];

function addUserSheet(name, rows) {
  const sheet = workbook.worksheets.add(name);
  sheet.showGridLines = false;
  sheet.getRange('A1:H1').values = [headers];
  if (rows.length) sheet.getRangeByIndexes(1, 0, rows.length, headers.length).values = rows;
  const lastRow = Math.max(2, rows.length + 1);
  sheet.getRange(`A1:H${lastRow}`).format = {
    borders: { preset: 'all', style: 'thin', color: '#D0D7DE' },
    verticalAlignment: 'center', wrapText: true,
  };
  sheet.getRange('A1:H1').format = {
    fill: '#D9EAD3', font: { bold: true, color: '#1F1F1F' },
    horizontalAlignment: 'center', verticalAlignment: 'center', rowHeight: 28,
    borders: { preset: 'all', style: 'thin', color: '#A6A6A6' },
  };
  [120, 190, 90, 330, 150, 85, 85, 85].forEach((width, index) => {
    sheet.getRangeByIndexes(0, index, lastRow, 1).format.columnWidthPx = width;
  });
  if (rows.length) sheet.getRange(`A2:H${lastRow}`).format.rowHeight = 26;
  sheet.freezePanes.freezeRows(1);
  sheet.tables.add(`A1:H${lastRow}`, true, `${name.replace(/[^A-Za-z0-9]/g, '') || 'Rules'}${workbook.worksheets.items.length}Table`);
  sheet.getRange('C2:C500').dataValidation = { rule: { type: 'list', values: ['单选','多选','步进'] } };
  for (const column of ['F','G','H']) sheet.getRange(`${column}2:${column}500`).dataValidation = { rule: { type: 'list', values: ['是','否'] } };
  return sheet;
}

addUserSheet('公共创建规则', publicRows);
addUserSheet('内江跑得快', []);
addUserSheet('地区玩法模板', templateRows);

const technical = workbook.worksheets.add('程序自动维护，请勿修改');
technical.showGridLines = false;
const technicalHeaders = ['记录类型','玩法工作表','可见行','地区显示名','玩法显示名','gameId','playFamily','playVersion','继承玩法','发布状态','排序','地区编码','字段键','提交值','最小值','最大值','步长','选项排序','帮助文字'];
const technicalRows = [
  ['身份','公共创建规则','—','公共','跑得快公共基础玩法',8,'poker:pao-de-kuai','1.0.0','无','启用',10,'CN-51-01','—','—','—','—','—','—','—'],
  ['身份','内江跑得快','—','内江','内江跑得快',629,'poker:pao-de-kuai','legacy-equivalent-1','跑得快公共基础玩法','启用',10,'CN-51-10','—','—','—','—','—','—','—'],
  ['身份','地区玩法模板','—','示例地区','示例跑得快',900001,'poker:pao-de-kuai','1.0.0','跑得快公共基础玩法','草稿',20,'CN-51-XX','—','—','—','—','—','—','—'],
  ['字段','公共创建规则',2,'—','—','—','—','—','—','—',10,'—','roundCount','8｜10｜16',8,16,2,'10｜20｜30','选择本房间进行的总局数。'],
  ['字段','公共创建规则',3,'—','—','—','—','—','—','—',20,'—','playerCount','2｜3｜4',2,4,1,'10｜20｜30','选择参与本房间的玩家人数。'],
  ['字段','公共创建规则',4,'—','—','—','—','—','—','—',30,'—','payerMode','OWNER','—','—','—','10','选择房卡支付方式。'],
  ['字段','公共创建规则',5,'—','—','—','—','—','—','—',40,'—','commonOptions','voice｜antiCheat｜timeoutDissolve','—','—','—','10｜20｜30','可以同时选择多个房间通用能力。'],
  ['字段','地区玩法模板',2,'—','—','—','—','—','—','—',100,'—','firstPlayRule','SPADE_THREE｜ANY_CARD','—','—','—','10｜20','选择首轮出牌要求。'],
  ['字段','地区玩法模板',3,'—','—','—','—','—','—','—',20,'—','playerCount','2｜3',2,3,1,'10｜20','覆盖公共人数选项示例。'],
];
technical.getRangeByIndexes(0, 0, 1, technicalHeaders.length).values = [technicalHeaders];
technical.getRangeByIndexes(1, 0, technicalRows.length, technicalHeaders.length).values = technicalRows;
technical.getRange(`A1:S${technicalRows.length + 1}`).format = { borders: { preset: 'all', style: 'thin', color: '#D0D7DE' }, wrapText: true };
technical.getRange('A1:S1').format = { fill: '#F4CCCC', font: { bold: true }, horizontalAlignment: 'center' };
technical.getRange('A1:S1').format.rowHeight = 26;
for (let index = 0; index < technicalHeaders.length; index += 1) technical.getRangeByIndexes(0, index, technicalRows.length + 1, 1).format.columnWidthPx = index === 1 ? 160 : 110;
technical.freezePanes.freezeRows(1);

await fs.mkdir(path.dirname(output), { recursive: true });
const exported = await SpreadsheetFile.exportXlsx(workbook);
await exported.save(output);
const inspect = await workbook.inspect({ kind: 'table', range: '公共创建规则!A1:H8', include: 'values,formulas', tableMaxRows: 8, tableMaxCols: 8 });
console.log(inspect.ndjson);
const errors = await workbook.inspect({ kind: 'match', searchTerm: '#REF!|#DIV/0!|#VALUE!|#NAME\\?|#N/A', options: { useRegex: true, maxResults: 100 }, summary: 'formula error scan' });
console.log(errors.ndjson);
const renderDirectory = path.join(serverRoot, 'work/spreadsheet-authoring');
await fs.mkdir(renderDirectory, { recursive: true });
for (const [sheetName, range] of [['公共创建规则','A1:H5'],['内江跑得快','A1:H2'],['地区玩法模板','A1:H3'],['程序自动维护，请勿修改','A1:S10']]) {
  const image = await workbook.render({ sheetName, range, scale: 1 });
  await fs.writeFile(path.join(renderDirectory, `创建房间-${sheetName}.png`), new Uint8Array(await image.arrayBuffer()));
}
const auditDirectory = path.join(serverRoot, 'work/audit/room-rules');
await fs.mkdir(auditDirectory, { recursive: true });
await fs.writeFile(path.join(auditDirectory, '跑得快创建房间规则表.template.inspect.ndjson'), `${inspect.ndjson}\n${errors.ndjson}\n`, 'utf8');
