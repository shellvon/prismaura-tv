import process from 'process';
export { process };

// Only the plugin frame needs these standard methods. Keep native implementations when present.
if (typeof Object.fromEntries !== 'function') require('core-js/es/object/from-entries');
if (typeof Object.hasOwn !== 'function') require('core-js/es/object/has-own');
if (typeof Array.prototype.flat !== 'function') require('core-js/es/array/flat');
if (typeof Array.prototype.flatMap !== 'function') require('core-js/es/array/flat-map');
if (typeof Array.prototype.at !== 'function') require('core-js/es/array/at');
if (typeof String.prototype.at !== 'function') require('core-js/es/string/at');
if (typeof String.prototype.replaceAll !== 'function') require('core-js/es/string/replace-all');
if (typeof String.prototype.matchAll !== 'function') require('core-js/es/string/match-all');
if (typeof AggregateError !== 'function') require('core-js/es/aggregate-error');
if (typeof Promise.allSettled !== 'function') require('core-js/es/promise/all-settled');
if (typeof Promise.any !== 'function') require('core-js/es/promise/any');
