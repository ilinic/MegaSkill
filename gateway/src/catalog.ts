import catalog from "../../shared/tools.json";
export const tools=catalog;
export const names=new Set(tools.map(t=>t.name));
