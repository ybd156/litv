function t(r){return r.error??r.last_error??""}function n(r){const e=r.status;return e==="ok"||e==="error"||e==="never"?e:t(r).trim()!==""?"error":r.last_fetch_at?"ok":"never"}export{n as d,t as s};
