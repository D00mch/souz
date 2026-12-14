import type { ToolResult } from "./protocol.ts";

export const demoTrainTool = {
  name:"demo.trains",
  description:"Return synthetic train data for the panel demo. No real tickets, prices or seat availability. Use schedule to list departures and availability to simulate a ticket service error.",
  parameters:{type:"object", properties:{
    operation:{type:"string", enum:["schedule","availability"]},
    date:{type:"string", description:"Travel date in YYYY-MM-DD format."},
  }, required:["operation","date"]},
};

const departures = [
  {number:"DEMO-101", departure:"09:10", arrival:"17:35"},
  {number:"DEMO-202", departure:"14:20", arrival:"22:50"},
];

export function runDemoTrainTool(args?:Record<string, unknown>):ToolResult {
  const {operation, date} = args ?? {};
  if (typeof date !== "string" || typeof operation !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(date) || !["schedule","availability"].includes(operation))
    return {status:"failed", error:{code:"invalid_demo_train_query", message:"Send a demo operation and a travel date."}};
  if (operation === "availability")
    return {status:"failed", error:{code:"demo_ticket_service_unavailable", message:"The test ticket service is unavailable."}};
  return {status:"succeeded", result:{simulated:true, from:"Санкт-Петербург", to:"Рыбинск", date, departures}};
}
