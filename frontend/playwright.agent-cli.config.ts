import {defineConfig} from '@playwright/test';
export default defineConfig({testDir:'./agent-cli-tests',outputDir:'./test-results/agent-cli',workers:1,use:{baseURL:'https://localhost:8797',ignoreHTTPSErrors:true,viewport:{width:1440,height:1000}},reporter:'list',timeout:900000});
