'use strict';
// Resolve a Java package within current production source roots, excluding target/ and test doubles.
const fs = require('node:fs');
const {resolve} = require('node:path');
const assert = require('node:assert/strict');
const modules = ['iam','studio','runtime','model','knowledge','tool','evaluation','domain-boot'];
const bases = ['contracts/business-types/src/main','cloudweave-common/core/src/main',
  ...modules.flatMap(module => ['business','main','http','tcc'].map(dir => 'services/'+module+'/src/'+dir))];

module.exports = function lessonSource(file, displayedPath) {
  assert.match(file, /^[a-z]+\/[A-Za-z0-9]+\.java$/);
  const hits = bases.map(base => base+'/java/io/cloudweave/'+file)
    .filter(path => fs.existsSync(resolve(__dirname,'..',path)));
  assert.equal(hits.length,1,'Missing or ambiguous source '+file);
  if (displayedPath !== undefined) assert.equal(displayedPath,hits[0],file);
  return fs.readFileSync(resolve(__dirname,'..',hits[0]),'utf8');
};
