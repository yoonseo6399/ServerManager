import {defineConfig} from '@playwright/test';
// Playwright empties this folder at the start, so two runs at the same time need two folders.
const port=process.env.SM_AGENT_E2E_PORT||'8797';
export default defineConfig({testDir:'./agent-cli-tests',outputDir:'./test-results/agent-cli-'+port,workers:1,use:{baseURL:'https://localhost:'+port,ignoreHTTPSErrors:true,viewport:{width:1440,height:1000}},reporter:'list',timeout:900000});
