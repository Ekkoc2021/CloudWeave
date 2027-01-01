'use strict';

const fs = require('node:fs');
const path = require('node:path');

// Read the record header, not its overloaded constructors. Annotation arguments
// and generic type arguments can contain commas, including across line breaks.
module.exports = function agentFields() {
  const file = path.resolve(__dirname,'../contracts/business-types/src/main/java/io/cloudweave/catalog/AgentSpec.java');
  const source = fs.readFileSync(file,'utf8');
  const start = /public\s+record\s+AgentSpec\s*\(/.exec(source);
  if (!start) throw Error('AgentSpec record not found');
  const fields = [];
  let from = start.index + start[0].length, depth = 0;
  for (let i = from; i < source.length; i++) {
    const ch = source[i];
    if (!depth && (ch === ',' || ch === ')')) {
      const name = source.slice(from, i).trim().match(/(\w+)$/)?.[1];
      if (!name) throw Error('Unrecognized AgentSpec field');
      fields.push(name);
      if (ch === ')') return fields;
      from = i + 1;
    } else if (ch === '(' || ch === '<') depth++;
    else if (ch === ')' || ch === '>') depth--;
  }
  throw Error('Unclosed AgentSpec record');
};
