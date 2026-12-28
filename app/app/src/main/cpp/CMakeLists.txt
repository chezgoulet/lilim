cmake_minimum_required(VERSION 3.22.1)
project(lilim-fadvise C)

add_library(lilim-fadvise SHARED fadvise.c)
